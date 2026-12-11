package com.backend.backend.transaction.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.backend.backend.auth.filter.JwtAuthenticationFilter;
import com.backend.backend.auth.model.User;
import com.backend.backend.auth.service.MyUserDetailsService;
import com.backend.backend.transaction.OtpTransactionService;
import com.backend.backend.transaction.Transaction;
import com.backend.backend.transaction.TransactionController;
import com.backend.backend.transaction.TransactionService;
import com.backend.backend.transaction.TransactionStatus;
import com.backend.backend.transaction.TransactionType;
import com.backend.backend.transaction.idempotency.TransactionIdempotencyService;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyConflictException;
import com.backend.backend.transaction.idempotency.customexception.InvalidIdempotencyKeyException;
import com.backend.backend.wallet.customexception.WalletNotFoundException;

@WebMvcTest(TransactionController.class)
@AutoConfigureMockMvc(addFilters = false)
public class TransactionControllerCreateTransferTest {
    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TransactionService transactionService;

    @MockitoBean
    private OtpTransactionService otpTransactionService;

    @MockitoBean
    private TransactionIdempotencyService transactionIdempotencyService;

    @MockitoBean
    private JwtAuthenticationFilter jwtAuthenticationFilter;

    @MockitoBean
    private MyUserDetailsService myUserDetailsService;

    private User principal;

    @BeforeEach
    void setUp() {
        principal = mock(User.class);
        when(principal.getEmail()).thenReturn("an@gmail.com");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static final String URL = "/api/v1/user/transaction/create/transfer";
    private static final String IDEM_KEY = "idem-transfer-001";
    private static final String VALID_BODY = "{\"amount\":500000,\"description\":\"Chuyen tien\",\"destinationWalletId\":\"wallet-2\"}";

    private ResultActions postTransfer(String json) throws Exception {
        return postTransfer(json, IDEM_KEY);
    }

    private ResultActions postTransfer(String json, String idempotencyKey) throws Exception {
        var req = post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json);
        if (idempotencyKey != null) {
            req.header("Idempotency-Key", idempotencyKey);
        }
        return mockMvc.perform(req).andDo(print());
    }

    private Transaction buildSavedTransaction() {
        Transaction saved = new Transaction();
        saved.setReferenceId("ref-1");
        saved.setType(TransactionType.TRANSFER);
        saved.setStatus(TransactionStatus.PENDING);
        saved.setSourceWalletId("wallet-1");
        saved.setDestinationWalletId("wallet-2");
        saved.setAmount(new BigDecimal("500000"));
        return saved;
    }

    private void stubServiceSuccess() {
        when(transactionIdempotencyService.createPendingWithIdempotency(
                any(User.class), any(), any(TransactionType.class), any(), any(), any()))
                .thenReturn(buildSavedTransaction());
    }

    // Với transfer, destinationWalletId là field hợp lệ do client gửi,
    // còn type / sourceWalletId / referenceId / status phải do server quyết định.
    @Test
    void createTransfer_clientSendsExtraFields_areIgnored() throws Exception {
        stubServiceSuccess();
        String body = """
                {"amount": 1000, "description": "Chuyen tien",
                 "destinationWalletId": "wallet-2",
                 "type": "WITHDRAW", "sourceWalletId": "hacker-wallet",
                 "referenceId": "my-ref", "status": "SUCCESS"}
                """;

        postTransfer(body).andExpect(status().isOk());

        verify(transactionIdempotencyService).createPendingWithIdempotency(
                same(principal),
                eq(IDEM_KEY),
                eq(TransactionType.TRANSFER),
                eq("wallet-2"),
                eq(new BigDecimal("1000")),
                eq("Chuyen tien"));
    }

    @Test
    void createTransfer_userHasNoWallet_returns4xxNotServerError() throws Exception {
        doThrow(new WalletNotFoundException("Ví không tồn tại"))
                .when(transactionIdempotencyService).createPendingWithIdempotency(
                        any(User.class), any(), any(TransactionType.class), any(), any(), any());

        postTransfer(VALID_BODY).andExpect(status().isNotFound());
    }

    @Test
    void createTransfer_missingIdempotencyKey_delegatesAndReturns400() throws Exception {
        doThrow(new InvalidIdempotencyKeyException("Header Idempotency-Key không được để trống"))
                .when(transactionIdempotencyService).createPendingWithIdempotency(
                        same(principal), isNull(), eq(TransactionType.TRANSFER), eq("wallet-2"),
                        eq(new BigDecimal("500000")), eq("Chuyen tien"));

        postTransfer(VALID_BODY, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Header Idempotency-Key không được để trống"));
    }

    @Test
    void createTransfer_idempotencyConflict_returns409() throws Exception {
        doThrow(new IdempotencyConflictException("Idempotency-Key đã được sử dụng cho một yêu cầu giao dịch khác"))
                .when(transactionIdempotencyService).createPendingWithIdempotency(
                        any(User.class), any(), any(TransactionType.class), any(), any(), any());

        postTransfer(VALID_BODY).andExpect(status().isConflict());
    }

    @Test
    void createTransfer_success_returnsTransactionDataInBody() throws Exception {
        stubServiceSuccess();

        postTransfer(VALID_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.referenceId").value("ref-1"))
                .andExpect(jsonPath("$.data.type").value("TRANSFER"))
                .andExpect(jsonPath("$.data.status").value("PENDING"));
    }

    @Test
    void createTransfer_malformedJson_returns400AndNoServiceCall() throws Exception {
        postTransfer("{\"amount\":").andExpect(status().isBadRequest());

        verifyNoInteractions(transactionIdempotencyService, transactionService);
    }

    @Test
    void createTransfer_emptyBody_returns400AndNoServiceCall() throws Exception {
        postTransfer("").andExpect(status().isBadRequest());

        verifyNoInteractions(transactionIdempotencyService, transactionService);
    }

    @Test
    void createTransfer_amountIsNotANumber_returns400AndNoServiceCall() throws Exception {
        postTransfer("{\"amount\":\"abc\",\"description\":\"x\",\"destinationWalletId\":\"wallet-2\"}")
                .andExpect(status().isBadRequest());

        verifyNoInteractions(transactionIdempotencyService, transactionService);
    }
}
