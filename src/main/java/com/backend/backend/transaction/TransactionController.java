package com.backend.backend.transaction;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.backend.backend.auth.model.User;
import com.backend.backend.dto.ApiResponse;
import com.backend.backend.transaction.dto.SendOtpRequest;
import com.backend.backend.transaction.dto.TopUpRequest;
import com.backend.backend.transaction.dto.TransactionResponse;
import com.backend.backend.transaction.dto.TransferRequest;
import com.backend.backend.transaction.dto.VerifyOtpRequest;
import com.backend.backend.transaction.dto.VerifyTransactionRequest;
import com.backend.backend.transaction.dto.WithdrawRequest;
import com.backend.backend.transaction.idempotency.TransactionIdempotencyService;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
public class TransactionController {
    private final TransactionService transactionService;
    private final OtpTransactionService otpTransactionService;
    private final TransactionIdempotencyService transactionIdempotencyService;

    @PostMapping("/user/transaction/create/top-up")
    public ApiResponse<TransactionResponse> createTopUp(
            @AuthenticationPrincipal User user,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody TopUpRequest request) {
        Transaction record = createPending(user, idempotencyKey, TransactionType.TOP_UP, null,
                request.getAmount(), request.getDescription());
        return new ApiResponse<>(0, "Success", TransactionResponse.from(record));
    }

    @PostMapping("/user/transaction/create/withdraw")
    public ApiResponse<TransactionResponse> createWithdraw(
            @AuthenticationPrincipal User user,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody WithdrawRequest request) {
        Transaction record = createPending(user, idempotencyKey, TransactionType.WITHDRAW, null,
                request.getAmount(), request.getDescription());
        return new ApiResponse<>(0, "Success", TransactionResponse.from(record));
    }

    @PostMapping("/user/transaction/create/transfer")
    public ApiResponse<TransactionResponse> createTransfer(
            @AuthenticationPrincipal User user,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody TransferRequest request) {
        Transaction record = createPending(user, idempotencyKey, TransactionType.TRANSFER,
                request.getDestinationWalletId(), request.getAmount(), request.getDescription());
        return new ApiResponse<>(0, "Success", TransactionResponse.from(record));
    }

    @PostMapping("/user/transaction/verify/send-otp")
    public ApiResponse<String> sendOtpVerify(@AuthenticationPrincipal User user, @RequestBody SendOtpRequest request) {
        Transaction transaction = transactionService.findTransactionByRefId(request.getReferenceId());
        otpTransactionService.transactionRequest(transaction, user.getEmail());
        return new ApiResponse<>(0, "Success", "Đã gửi mã xác thực otp");
    }

    @PostMapping("/user/transaction/verify/verify-otp")
    public ApiResponse<String> verifyOtp(@AuthenticationPrincipal User user, @RequestBody VerifyOtpRequest request) {
        Transaction transaction = transactionService.findTransactionByRefId(request.getReferenceId());
        String token = otpTransactionService.verifyTransactionOtp(transaction, user.getEmail(),
                request.getRawOtp());

        return new ApiResponse<>(0, "Success", token);
    }

    @PostMapping("/user/transaction/execute")
    public ApiResponse<TransactionResponse> excecute(@AuthenticationPrincipal User user,
            @RequestBody VerifyTransactionRequest request) {
        Transaction transaction = transactionService.findTransactionByRefId(request.getReferenceId());
        String rawToken = request.getRawToken();
        otpTransactionService.verifyTransaction(transaction, user.getEmail(), rawToken);
        transaction = transactionService.findTransactionByRefId(transaction.getReferenceId());
        return new ApiResponse<>(0, "Success", TransactionResponse.from(transaction));
    }

    // Phiên bản cũ không có idempotency-key xu li tao trung giao dich
    // private Transaction createPending(User user, TransactionType type, String
    // destinationWalletId,
    // BigDecimal amount, String description) {
    // String sourceWalletId =
    // walletService.getWalletDetails(user.getEmail()).getId();
    // String destWalletId = type == TransactionType.TRANSFER ? destinationWalletId
    // : sourceWalletId;
    // String referenceId = UUID.randomUUID().toString();

    // transactionService.transactionRecord(transactionService.toTransaction(
    // new TransactionRequest(referenceId, type, sourceWalletId, destWalletId,
    // amount, description)));
    // return transactionService.findTransactionByRefId(referenceId);
    // }

    private Transaction createPending(
            User user,
            String idempotencyKey,
            TransactionType type,
            String destinationWalletId,
            BigDecimal amount,
            String description) {
        return transactionIdempotencyService.createPendingWithIdempotency(
                user, idempotencyKey, type, destinationWalletId, amount, description);
    }

}
