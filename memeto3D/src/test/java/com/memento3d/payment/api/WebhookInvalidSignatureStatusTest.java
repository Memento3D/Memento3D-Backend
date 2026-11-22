package com.memento3d.payment.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memento3d.payment.application.service.PaymentService;
import com.memento3d.payment.domain.exception.PaymentSecurityException;
import com.memento3d.payment.infrastructure.gateway.momo.dto.MomoIpnRequest;
import com.memento3d.payment.infrastructure.gateway.zalopay.dto.ZaloPayCallbackRequest;
import com.memento3d.shared.api.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BR-PAY-001: a webhook whose signature does not verify must be answered with HTTP 400. The signature maths is
 * covered elsewhere; this checks the HTTP status the gateways actually see. Each test also verifies that the
 * service was really reached, so a 400 caused by a malformed body cannot make the test pass by accident.
 */
@ExtendWith(MockitoExtension.class)
class WebhookInvalidSignatureStatusTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock private PaymentService paymentService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new PaymentWebhookController(paymentService))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    @DisplayName("MoMo IPN with a bad signature -> 400")
    void momoInvalidSignatureIs400() throws Exception {
        MomoIpnRequest ipn = MomoIpnRequest.builder().partnerCode("MOMO").orderId("MM_1").requestId("REQ_1")
                .amount(50000L).resultCode(0).signature("bad").build();
        when(paymentService.processMomoIpn(any())).thenThrow(new PaymentSecurityException("Invalid MoMo IPN signature"));

        mockMvc.perform(post("/api/v1/webhooks/payments/momo").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ipn)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid MoMo IPN signature"));

        verify(paymentService).processMomoIpn(any());
    }

    @Test
    @DisplayName("ZaloPay callback with a bad MAC -> 400")
    void zaloPayInvalidMacIs400() throws Exception {
        ZaloPayCallbackRequest callback = ZaloPayCallbackRequest.builder().data("{}").mac("bad").type(1).build();
        when(paymentService.processZaloPayCallback(any())).thenThrow(new PaymentSecurityException("Invalid ZaloPay callback MAC"));

        mockMvc.perform(post("/api/v1/webhooks/payments/zalopay").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(callback)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid ZaloPay callback MAC"));

        verify(paymentService).processZaloPayCallback(any());
    }
}
