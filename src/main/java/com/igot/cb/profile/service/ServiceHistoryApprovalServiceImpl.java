package com.igot.cb.profile.service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.igot.cb.profile.model.WorkflowServiceHistoryEvent;
import com.igot.cb.transactional.cassandrautils.CassandraOperation;
import com.igot.cb.transactional.redis.cache.CacheService;
import com.igot.cb.util.ApiResponse;
import com.igot.cb.util.CbServerProperties;
import com.igot.cb.util.Constants;
import com.igot.cb.util.ProjectUtil;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Applies the org-transfer/designation-change service-history approval events published by
 * sunbird-cb-workflow to the user's serviceHistory context in user_extended_profile.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ServiceHistoryApprovalServiceImpl implements ServiceHistoryApprovalService {

    private static final String ACTION_ORG_TRANSFER = "org-transfer";
    private static final String ACTION_DESIGNATION_CHANGE = "designation-change";
    private static final String EXTENDED_PROFILE_CACHE_PREFIX = "user:extendedProfile";

    private final CassandraOperation cassandraOperation;

    private final ObjectMapper mapper;

    private final ProjectUtil projectUtil;

    private final CbServerProperties cbServerProperties;

    private final CacheService cacheService;

    @Override
    public boolean processServiceHistoryApprovalEvent(List<WorkflowServiceHistoryEvent> events) {
        if (CollectionUtils.isEmpty(events) || events.size() != 2) {
            log.warn("Invalid service history approval event payload, expected 2 entries but got: {}",
                    events == null ? 0 : events.size());
            return false;
        }

        WorkflowServiceHistoryEvent previousEvent = findEntryByType(events, Constants.ENTRY_TYPE_PREVIOUS);
        WorkflowServiceHistoryEvent currentEvent = findEntryByType(events, Constants.ENTRY_TYPE_CURRENT);
        if (previousEvent == null || currentEvent == null) {
            log.warn("Missing PREVIOUS/CURRENT entry in service history approval event for wfId: {}",
                    events.get(0).getWfId());
            return false;
        }

        String userId = currentEvent.getUserId();
        if (!isUserActive(userId)) {
            log.warn("Skipping service history approval event for inactive/unknown userId: {}, wfId: {}", userId,
                    currentEvent.getWfId());
            return false;
        }

        if (Constants.APPROVAL_TYPE_DESIGNATION.equalsIgnoreCase(currentEvent.getApprovalType())) {
            return applyDesignationChange(userId, previousEvent, currentEvent);
        }
        return applyOrgTransfer(userId, previousEvent, currentEvent);
    }

    /**
     * Applies an org-transfer approval, mirroring {@link #applyDesignationChange}: orgId is
     * required to differ between PREVIOUS and CURRENT; designation is carried through unchanged
     * and is not checked. The highest-index entry is validated against the PREVIOUS event's orgId
     * only.
     */
    private boolean applyOrgTransfer(String userId, WorkflowServiceHistoryEvent previousEvent,
            WorkflowServiceHistoryEvent currentEvent) {
        if (StringUtils.equals(previousEvent.getOrgId(), currentEvent.getOrgId())) {
            log.info(
                    "Previous and current orgId are both '{}' for userId: {}, wfId: {}; already up to date, skipping.",
                    currentEvent.getOrgId(), userId, currentEvent.getWfId());
            return false;
        }
        return closeAndAppendMatchingEntry(userId, previousEvent, currentEvent, ACTION_ORG_TRANSFER,
                entry -> StringUtils.equals(previousEvent.getOrgId(), (String) entry.get(Constants.ORG_ID)));
    }

    /**
     * Applies a designation-change approval, mirroring {@link #applyOrgTransfer}: the highest-index
     * entry is validated against the PREVIOUS event's orgId and designation together.
     */
    private boolean applyDesignationChange(String userId, WorkflowServiceHistoryEvent previousEvent,
            WorkflowServiceHistoryEvent currentEvent) {
        if (StringUtils.equals(previousEvent.getDesignation(), currentEvent.getDesignation())) {
            log.info(
                    "Previous and current designation are both '{}' for userId: {}, wfId: {}; already up to date, skipping.",
                    currentEvent.getDesignation(), userId, currentEvent.getWfId());
            return false;
        }
        return closeAndAppendMatchingEntry(userId, previousEvent, currentEvent, ACTION_DESIGNATION_CHANGE,
                entry -> matchesPreviousEvent(entry, previousEvent));
    }

    /**
     * Shared close-and-append flow for both approval types: loads the existing serviceHistory list
     * and finds the highest-index entry. If none exists, the user is new to the platform and the
     * CURRENT event is appended at index 0. Otherwise the highest-index entry is validated with
     * {@code matchesPrevious}, closed out, and a new entry is appended at highestIndex + 1.
     * Persists and logs under the given action label.
     */
    private boolean closeAndAppendMatchingEntry(String userId, WorkflowServiceHistoryEvent previousEvent,
            WorkflowServiceHistoryEvent currentEvent, String actionLabel,
            Predicate<Map<String, Object>> matchesPrevious) {
        List<Map<String, Object>> existingList = getExistingContextData(userId);
        Map<String, Object> highestIndexEntry = findHighestIndexEntry(existingList);

        if (highestIndexEntry == null) {
            return bootstrapNewUserHistory(userId, existingList, previousEvent, currentEvent, actionLabel);
        }

        if (ACTION_DESIGNATION_CHANGE.equals(actionLabel)) {
            String createdDate = (String) highestIndexEntry.get(Constants.CREATED_DATE);
            boolean orgIdMatches = StringUtils.equals(currentEvent.getOrgId(),
                    (String) highestIndexEntry.get(Constants.ORG_ID));
            if (orgIdMatches && isWithinMergeWindow(createdDate, currentEvent.getTimestamp())) {
                return mergeIntoHighestEntry(userId, existingList, highestIndexEntry, currentEvent, actionLabel);
            }
        }

        if (!matchesPrevious.test(highestIndexEntry)) {
            log.warn(
                    "Highest-index service history entry does not match PREVIOUS event for userId: {}, wfId: {}; skipping.",
                    userId, currentEvent.getWfId());
            return false;
        }

        int newIndex = resolveNextIndexAndCloseExisting(userId, highestIndexEntry, currentEvent);
        existingList.add(buildIndexedServiceHistoryEntry(currentEvent, newIndex));

        if (!saveContextData(userId, existingList)) {
            log.error("Failed to persist {} service history update for userId: {}, wfId: {}", actionLabel, userId,
                    currentEvent.getWfId());
            return false;
        }

        evictExtendedProfileCache(userId);
        log.info("Applied {} service history event for userId: {}, wfId: {}", actionLabel, userId,
                currentEvent.getWfId());
        return true;
    }

    private boolean matchesPreviousEvent(Map<String, Object> entry, WorkflowServiceHistoryEvent previousEvent) {
        return StringUtils.equals(previousEvent.getOrgId(), (String) entry.get(Constants.ORG_ID))
                && StringUtils.equals(previousEvent.getDesignation(), (String) entry.get(Constants.DESIGNATION));
    }

    private Map<String, Object> findHighestIndexEntry(List<Map<String, Object>> existingList) {
        return existingList.stream()
                .max(Comparator.comparingInt(entry -> toIndex(entry.get(Constants.INDEX))))
                .orElse(null);
    }

    private int toIndex(Object indexValue) {
        if (indexValue instanceof Number number) {
            return number.intValue();
        }
        if (indexValue instanceof String str && StringUtils.isNotBlank(str)) {
            try {
                return Integer.parseInt(str);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    private Map<String, Object> buildIndexedServiceHistoryEntry(WorkflowServiceHistoryEvent currentEvent,
            int index) {
        Map<String, Object> entry = buildServiceHistoryEntry(currentEvent);
        entry.put(Constants.INDEX, index);
        return entry;
    }

    private WorkflowServiceHistoryEvent findEntryByType(List<WorkflowServiceHistoryEvent> events, String entryType) {
        return events.stream()
                .filter(event -> entryType.equalsIgnoreCase(event.getEntryType()))
                .findFirst()
                .orElse(null);
    }

    private Map<String, Object> buildServiceHistoryEntry(WorkflowServiceHistoryEvent currentEvent) {
        Map<String, Object> entry = new HashMap<>();
        entry.put(Constants.UUID, UUID.randomUUID().toString());
        entry.put(Constants.DESIGNATION, currentEvent.getDesignation());
        entry.put(Constants.ORG_NAME, currentEvent.getOrgName());
        entry.put(Constants.ORG_ID, currentEvent.getOrgId());
        entry.put(Constants.CURRENTLY_WORKING, Boolean.TRUE.toString());
        entry.put(Constants.APPROVED_VIA_WORKFLOW, Boolean.TRUE.toString());
        entry.put(Constants.CREATED_DATE, StringUtils.isNotBlank(currentEvent.getTimestamp())
                ? currentEvent.getTimestamp()
                : Instant.now().toString());
        return entry;
    }

    private boolean isUserActive(String userId) {
        if (StringUtils.isBlank(userId)) {
            return false;
        }
        List<Map<String, Object>> userRecords = cassandraOperation.getRecordsByPropertiesByKey(
                Constants.KEYSPACE_SUNBIRD, Constants.USER, Map.of(Constants.ID, userId),
                List.of(Constants.ID, Constants.ISDELETED), userId);
        if (CollectionUtils.isEmpty(userRecords)) {
            return false;
        }
        return !Boolean.TRUE.equals(userRecords.get(0).get(Constants.ISDELETED));
    }

    private List<Map<String, Object>> getExistingContextData(String userId) {
        Map<String, Object> query = Map.of(Constants.USERID_KEY, userId, Constants.CONTEXT_TYPE,
                Constants.SERVICE_HISTORY);
        List<Map<String, Object>> rows = cassandraOperation.getRecordsByPropertiesByKey(Constants.KEYSPACE_SUNBIRD,
                Constants.TABLE_USER_EXTENDED_PROFILE, query, null, null);
        if (rows != null && !rows.isEmpty()) {
            String json = (String) rows.get(0).get(Constants.CONTEXT_DATA);
            try {
                return projectUtil.parseListOfMap(json);
            } catch (IOException e) {
                log.error("Error parsing existing serviceHistory data for userId: {}", userId, e);
            }
        }
        return new ArrayList<>();
    }

    private boolean saveContextData(String userId, List<Map<String, Object>> dataList) {
        try {
            String finalJson = mapper.writeValueAsString(dataList);
            Map<String, Object> query = new HashMap<>();
            query.put(Constants.USERID_KEY, userId);
            query.put(Constants.CONTEXT_TYPE, Constants.SERVICE_HISTORY);
            query.put(Constants.CONTEXT_DATA, finalJson);
            ApiResponse insertResponse = (ApiResponse) cassandraOperation.insertRecord(Constants.KEYSPACE_SUNBIRD,
                    Constants.TABLE_USER_EXTENDED_PROFILE, query);
            boolean success = Constants.SUCCESS.equalsIgnoreCase((String) insertResponse.get(Constants.RESPONSE));
            if (success) {
                // lms caches the set of contextTypes present for profile-completion; a new row changes it
                cacheService.evictUserProfileField(userId, CacheService.USER_PROFILE_FIELD_EXT_CTX);
            }
            return success;
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize serviceHistory data for userId: {}", userId, e);
        }
        return false;
    }

    /**
     * Resolves the index for the entry about to be appended. When {@code highestIndexEntry} is
     * {@code null} the user has no prior serviceHistory, so index 0 is used and nothing is closed.
     * Otherwise the existing highest-index entry is closed out and index highestIndex + 1 is
     * returned.
     */
    private int resolveNextIndexAndCloseExisting(String userId, Map<String, Object> highestIndexEntry,
            WorkflowServiceHistoryEvent currentEvent) {
        if (highestIndexEntry == null) {
            log.info("No existing service history entries found for userId: {}, wfId: {}; treating as new user.",
                    userId, currentEvent.getWfId());
            return 0;
        }
        int newIndex = toIndex(highestIndexEntry.get(Constants.INDEX)) + 1;
        highestIndexEntry.put(Constants.END_DATE, Instant.now().toString());
        highestIndexEntry.put(Constants.CURRENTLY_WORKING, Boolean.FALSE.toString());
        return newIndex;
    }

    /**
     * Merge-window fast-path for designation-change: updates ONLY the highest-index entry's
     * designation from the incoming CURRENT event and persists the list back to Cassandra. orgId
     * and orgName are left untouched so a prior ORG_TRANSFER that already updated them is
     * preserved. No new entry is appended; index, createdDate, currentlyWorking stay as-is.
     */
    private boolean mergeIntoHighestEntry(String userId, List<Map<String, Object>> existingList,
            Map<String, Object> highestIndexEntry, WorkflowServiceHistoryEvent currentEvent, String actionLabel) {
        highestIndexEntry.put(Constants.DESIGNATION, currentEvent.getDesignation());
        if (!saveContextData(userId, existingList)) {
            log.error("Failed to persist merged {} service history for userId: {}, wfId: {}", actionLabel, userId,
                    currentEvent.getWfId());
            return false;
        }
        evictExtendedProfileCache(userId);
        log.info("Merged {} service history event into highest-index entry for userId: {}, wfId: {}", actionLabel,
                userId, currentEvent.getWfId());
        return true;
    }

    /**
     * Bootstraps serviceHistory for a brand-new user: writes the PREVIOUS event payload as a
     * closed index-0 entry (currentlyWorking=false, endDate=current event's timestamp) and the
     * CURRENT event payload as the open index-1 entry. Persists both in a single save.
     */
    private boolean bootstrapNewUserHistory(String userId, List<Map<String, Object>> existingList,
            WorkflowServiceHistoryEvent previousEvent, WorkflowServiceHistoryEvent currentEvent, String actionLabel) {
        Map<String, Object> closedPrevious = buildIndexedServiceHistoryEntry(previousEvent, 0);
        closedPrevious.put(Constants.CURRENTLY_WORKING, Boolean.FALSE.toString());
        closedPrevious.put(Constants.END_DATE, StringUtils.isNotBlank(currentEvent.getTimestamp())
                ? currentEvent.getTimestamp()
                : Instant.now().toString());
        existingList.add(closedPrevious);
        existingList.add(buildIndexedServiceHistoryEntry(currentEvent, 1));

        if (!saveContextData(userId, existingList)) {
            log.error("Failed to persist bootstrap {} service history for userId: {}, wfId: {}", actionLabel, userId,
                    currentEvent.getWfId());
            return false;
        }
        evictExtendedProfileCache(userId);
        log.info("Bootstrapped {} service history for new userId: {}, wfId: {}", actionLabel, userId,
                currentEvent.getWfId());
        return true;
    }

    /**
     * Returns true when the delta between an existing entry's createdDate and an incoming event's
     * timestamp is within the configured merge window (kafka.service.history.merge.window.seconds).
     * Blank or unparseable inputs are treated as outside the window.
     */
    private boolean isWithinMergeWindow(String createdDate, String eventTimestamp) {
        if (StringUtils.isBlank(createdDate) || StringUtils.isBlank(eventTimestamp)) {
            return false;
        }
        try {
            Instant created = Instant.parse(createdDate);
            Instant eventTs = Instant.parse(eventTimestamp);
            long deltaSeconds = Math.abs(Duration.between(created, eventTs).getSeconds());
            return deltaSeconds <= cbServerProperties.getServiceHistoryMergeWindowSeconds();
        } catch (DateTimeParseException e) {
            log.warn("Unparseable timestamp (createdDate='{}', eventTimestamp='{}'); treating as outside merge window.",
                    createdDate, eventTimestamp);
            return false;
        }
    }

    /**
     * Returns true when the delta between an existing entry's createdDate and an incoming event's
     * timestamp is within the configured merge window (kafka.service.history.merge.window.seconds).
     * Blank or unparseable inputs are treated as outside the window.
     */
    private void evictExtendedProfileCache(String userId) {
        try {
            String contextKey = String.join(":", EXTENDED_PROFILE_CACHE_PREFIX, Constants.SERVICE_HISTORY, userId);
            String allKey = String.join(":", EXTENDED_PROFILE_CACHE_PREFIX, "all", userId);
            cacheService.removeCache(contextKey);
            cacheService.removeCache(allKey);
            log.info("Evicted extended profile cache for userId: {}", userId);
        } catch (Exception e) {
            log.warn("Failed to evict extended profile cache for userId: {}: {}", userId, e.getMessage());
        }
    }
}
