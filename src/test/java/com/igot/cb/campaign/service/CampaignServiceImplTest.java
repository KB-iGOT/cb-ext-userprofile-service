package com.igot.cb.campaign.service;

import com.igot.cb.common.KafkaEventPublisher;
import com.igot.cb.util.ApiResponse;
import com.igot.cb.util.CbServerProperties;
import com.igot.cb.util.Constants;
import com.igot.cb.util.ProjectUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CampaignServiceImplTest {

    private static final String TEST_TOPIC = "special.campaign.nlh.sevabhav26";

    @Mock
    private KafkaEventPublisher kafkaEventPublisher;

    @Mock
    private CbServerProperties cbServerProperties;

    @InjectMocks
    private CampaignServiceImpl campaignService;

    private Map<String, Object> validPayload;

    @BeforeEach
    void setUp() {
        validPayload = new HashMap<>();
        validPayload.put("campaignId", "Seva Bhav");
        validPayload.put("email", "john.doe@example.com");
        validPayload.put("phone", "9876543210");
        validPayload.put("name", "John Doe");
        validPayload.put("consent", true);
        validPayload.put("consentVersion", 1);
        validPayload.put("source", "Web Portal");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testCreateLead_Success() {
        when(cbServerProperties.getCampaignTopicName()).thenReturn(TEST_TOPIC);

        ApiResponse response = campaignService.createLead(validPayload);

        assertNotNull(response);
        assertEquals(HttpStatus.OK, response.getResponseCode());
        assertEquals(Constants.SUCCESS, response.getParams().getStatus());
        assertEquals(Constants.SUCCESS, response.getResult().get(Constants.RESPONSE));

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaEventPublisher, times(1)).publish(eq(TEST_TOPIC), eq("9876543210"), eventCaptor.capture());
        Map<String, Object> event = eventCaptor.getValue();
        assertEquals("john.doe@example.com", event.get(Constants.EMAIL));
        assertNotNull(event.get(Constants.ETS));
        assertTrue(((Long) event.get(Constants.ETS)) > 0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testCreateLead_Success_WithoutEmail() {
        when(cbServerProperties.getCampaignTopicName()).thenReturn(TEST_TOPIC);
        validPayload.remove("email");

        ApiResponse response = campaignService.createLead(validPayload);

        assertNotNull(response);
        assertEquals(HttpStatus.OK, response.getResponseCode());
        assertEquals(Constants.SUCCESS, response.getParams().getStatus());

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaEventPublisher, times(1)).publish(eq(TEST_TOPIC), eq("9876543210"), eventCaptor.capture());
        Map<String, Object> event = eventCaptor.getValue();
        assertNull(event.get(Constants.EMAIL));
        assertNotNull(event.get(Constants.ETS));
        assertTrue(((Long) event.get(Constants.ETS)) > 0);
    }

    @Test
    void testCreateLead_Success_WithBlankEmail() {
        when(cbServerProperties.getCampaignTopicName()).thenReturn(TEST_TOPIC);
        validPayload.put("email", "   ");

        ApiResponse response = campaignService.createLead(validPayload);

        assertNotNull(response);
        assertEquals(HttpStatus.OK, response.getResponseCode());
        assertEquals(Constants.SUCCESS, response.getParams().getStatus());
        verify(kafkaEventPublisher, times(1)).publish(eq(TEST_TOPIC), eq("9876543210"), anyMap());
    }

    @Test
    void testCreateLead_Success_WrappedInRequestAndDataObject() {
        when(cbServerProperties.getCampaignTopicName()).thenReturn(TEST_TOPIC);
        Map<String, Object> dataWrapper = new HashMap<>();
        dataWrapper.put(Constants.DATA, validPayload);
        Map<String, Object> requestWrapper = new HashMap<>();
        requestWrapper.put(Constants.REQUEST, dataWrapper);

        ApiResponse response = campaignService.createLead(requestWrapper);

        assertNotNull(response);
        assertEquals(HttpStatus.OK, response.getResponseCode());
        assertEquals(Constants.SUCCESS, response.getParams().getStatus());
        verify(kafkaEventPublisher, times(1)).publish(eq(TEST_TOPIC), eq("9876543210"), anyMap());
    }

    @Test
    void testCreateLead_Success_WrappedInRequestObject() {
        when(cbServerProperties.getCampaignTopicName()).thenReturn(TEST_TOPIC);
        Map<String, Object> wrapper = new HashMap<>();
        wrapper.put(Constants.REQUEST, validPayload);

        ApiResponse response = campaignService.createLead(wrapper);

        assertNotNull(response);
        assertEquals(HttpStatus.OK, response.getResponseCode());
        assertEquals(Constants.SUCCESS, response.getParams().getStatus());
        verify(kafkaEventPublisher, times(1)).publish(eq(TEST_TOPIC), eq("9876543210"), anyMap());
    }

    @Test
    void testCreateLead_MobileAttributeNotAccepted_ReturnsBadRequest() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("campaignId", "Seva Bhav");
        payload.put("mobile", "9123456789");
        payload.put("name", "Jane Doe");
        payload.put("consent", true);
        payload.put("consentVersion", 2);
        payload.put("source", "Web Portal");

        ApiResponse response = campaignService.createLead(payload);

        assertNotNull(response);
        assertEquals(HttpStatus.BAD_REQUEST, response.getResponseCode());
        assertEquals(Constants.FAILED, response.getParams().getStatus());
        assertEquals("phone cannot be null or empty", response.getParams().getErrMsg());
        verifyNoInteractions(kafkaEventPublisher);
    }

    @Test
    void testCreateLead_EmptyBody_ReturnsBadRequest() {
        ApiResponse response = campaignService.createLead(new HashMap<>());

        assertNotNull(response);
        assertEquals(HttpStatus.BAD_REQUEST, response.getResponseCode());
        assertEquals(Constants.FAILED, response.getParams().getStatus());
        assertEquals("Request body cannot be empty", response.getParams().getErrMsg());
        verifyNoInteractions(kafkaEventPublisher);
    }

    @ParameterizedTest(name = "missing {0}")
    @MethodSource("missingMandatoryFieldProvider")
    void testCreateLead_MissingMandatoryField_ReturnsBadRequest(String fieldKey, String expectedErrMsg) {
        validPayload.remove(fieldKey);
        ApiResponse response = campaignService.createLead(validPayload);

        assertNotNull(response);
        assertEquals(HttpStatus.BAD_REQUEST, response.getResponseCode());
        assertEquals(expectedErrMsg, response.getParams().getErrMsg());
        verifyNoInteractions(kafkaEventPublisher);
    }

    private static Stream<Arguments> missingMandatoryFieldProvider() {
        return Stream.of(
                Arguments.of("campaignId", "campaignId cannot be null or empty"),
                Arguments.of("phone", "phone cannot be null or empty"),
                Arguments.of("name", "name cannot be null or empty"),
                Arguments.of("consent", "consent cannot be null"),
                Arguments.of("consentVersion", "consentVersion cannot be null or empty"),
                Arguments.of("source", "source cannot be null or empty")
        );
    }

    @ParameterizedTest(name = "{index}: invalid {0}={1}")
    @MethodSource("invalidFieldValueProvider")
    void testCreateLead_InvalidFieldValue_ReturnsBadRequest(String fieldKey, Object invalidValue, String expectedErrMsg) {
        validPayload.put(fieldKey, invalidValue);
        ApiResponse response = campaignService.createLead(validPayload);

        assertNotNull(response);
        assertEquals(HttpStatus.BAD_REQUEST, response.getResponseCode());
        assertEquals(expectedErrMsg, response.getParams().getErrMsg());
        verifyNoInteractions(kafkaEventPublisher);
    }

    private static Stream<Arguments> invalidFieldValueProvider() {
        return Stream.of(
                Arguments.of("campaignId", "Other Campaign", "Invalid campaignid. Only 'Seva Bhav' is accepted"),
                Arguments.of("email", "invalid-email-format", "Invalid email pattern"),
                Arguments.of("phone", "12345", "Invalid mobile number. It must be a 10-digit number"),
                Arguments.of("phone", "123456789012", "Invalid mobile number. It must be a 10-digit number"),
                Arguments.of("phone", "98765abcde", "Invalid mobile number. It must be a 10-digit number"),
                Arguments.of("consent", "not-a-boolean", "consent must be a boolean value"),
                Arguments.of("consentVersion", 0, "consentVersion must be a valid positive number")
        );
    }

    @Test
    void testCreateLead_PublishThrowsException_ReturnsInternalServerError() {
        when(cbServerProperties.getCampaignTopicName()).thenReturn(TEST_TOPIC);
        doThrow(new RuntimeException("Kafka connection timed out"))
                .when(kafkaEventPublisher).publish(anyString(), anyString(), anyMap());

        ApiResponse response = campaignService.createLead(validPayload);

        assertNotNull(response);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getResponseCode());
        assertEquals(Constants.FAILED, response.getParams().getStatus());
        assertEquals("Internal server error occurred while processing campaign lead", response.getParams().getErrMsg());
    }

    @Test
    void testValidation_Success() {
        ApiResponse apiResponse = ProjectUtil.createDefaultResponse(Constants.API_CAMPAIGN_REGISTER);
        boolean isValid = campaignService.validation(apiResponse, validPayload);

        assertTrue(isValid);
        assertEquals(HttpStatus.OK, apiResponse.getResponseCode());
        assertEquals(Constants.SUCCESS, apiResponse.getParams().getStatus());
    }

    @Test
    void testValidation_Failure_UpdatesApiResponse() {
        ApiResponse apiResponse = ProjectUtil.createDefaultResponse(Constants.API_CAMPAIGN_REGISTER);
        validPayload.put("campaignId", "Invalid Campaign");

        boolean isValid = campaignService.validation(apiResponse, validPayload);

        assertFalse(isValid);
        assertEquals(HttpStatus.BAD_REQUEST, apiResponse.getResponseCode());
        assertEquals(Constants.FAILED, apiResponse.getParams().getStatus());
        assertEquals("Invalid campaignid. Only 'Seva Bhav' is accepted", apiResponse.getParams().getErrMsg());
    }
}
