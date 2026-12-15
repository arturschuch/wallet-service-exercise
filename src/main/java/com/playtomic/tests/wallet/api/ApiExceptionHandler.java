package com.playtomic.tests.wallet.api;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.playtomic.tests.wallet.core.DepositNotCreditedException;
import com.playtomic.tests.wallet.core.DepositRejectedException;
import com.playtomic.tests.wallet.core.IdempotencyConflictException;
import com.playtomic.tests.wallet.core.InsufficientFundsException;
import com.playtomic.tests.wallet.core.PaymentGatewayException;
import com.playtomic.tests.wallet.core.PaymentGatewayUnavailableException;
import com.playtomic.tests.wallet.core.PurchaseNotFoundException;
import com.playtomic.tests.wallet.core.WalletNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;
import java.util.TreeMap;

/**
 * Turns every error into an RFC 7807 problem document. The base class already does it
 * for Spring's own exceptions (bad UUID, missing header, unreadable body, ...), and the
 * last handler here does it for whatever nobody expected.
 */
@RestControllerAdvice
@Slf4j
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final PropertyNamingStrategies.NamingBase JSON_NAMES = new PropertyNamingStrategies.SnakeCaseStrategy();

    @ExceptionHandler({WalletNotFoundException.class, PurchaseNotFoundException.class})
    ProblemDetail notFound(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    ProblemDetail idempotencyConflict(IdempotencyConflictException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    /** The request is valid, but it cannot be carried out: the card was refused, or the wallet has too little. */
    @ExceptionHandler({DepositRejectedException.class, InsufficientFundsException.class})
    ProblemDetail rejected(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
    }

    // The two below are logged where they happen, in the deposit, and not here:
    // a replay of the same key gets the same answer without anything having failed again.

    @ExceptionHandler(PaymentGatewayException.class)
    ProblemDetail paymentsPlatformFailed(PaymentGatewayException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
                "The charge needs reconciliation. Nothing was added to the wallet. "
                        + "Keep the original idempotency key and check the transaction history. "
                        + "A new key can charge the card again.");
    }

    @ExceptionHandler(PaymentGatewayUnavailableException.class)
    ProblemDetail paymentsPlatformUnavailable(PaymentGatewayUnavailableException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The payments platform is not available. Nothing was charged and the deposit failed. "
                        + "Try again later with a new idempotency key.");
    }

    @ExceptionHandler(DepositNotCreditedException.class)
    ProblemDetail depositNotCredited(DepositNotCreditedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "The card was charged but the wallet could not be credited. The deposit failed and the charge "
                        + "is refunded, or recorded to be refunded. Check the transaction history for confirmation.");
    }

    /** Anything that was not expected. The cause goes to the log, not to the client. */
    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception e) {
        log.error("Unexpected error", e);
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "The request could not be completed because of an unexpected error.");
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
                                                                  HttpHeaders headers,
                                                                  HttpStatusCode status,
                                                                  WebRequest request) {
        Map<String, String> errors = new TreeMap<>();
        e.getBindingResult().getFieldErrors().forEach(error -> addError(errors, error.getField(), error));
        return invalidRequest(e, e.getBody(), errors, headers, status, request);
    }

    /** Raised instead of the one above when the method also validates plain parameters, like a header. */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException e,
                                                                            HttpHeaders headers,
                                                                            HttpStatusCode status,
                                                                            WebRequest request) {
        Map<String, String> errors = new TreeMap<>();
        for (ParameterValidationResult result : e.getAllValidationResults()) {
            if (result instanceof ParameterErrors body) {
                body.getFieldErrors().forEach(error -> addError(errors, error.getField(), error));
            } else {
                String parameter = result.getMethodParameter().getParameterName();
                result.getResolvableErrors().forEach(error -> addError(errors, parameter, error));
            }
        }
        return invalidRequest(e, e.getBody(), errors, headers, status, request);
    }

    private ResponseEntity<Object> invalidRequest(Exception e,
                                                  ProblemDetail problem,
                                                  Map<String, String> errors,
                                                  HttpHeaders headers,
                                                  HttpStatusCode status,
                                                  WebRequest request) {
        problem.setProperty("errors", errors);
        return handleExceptionInternal(e, problem, headers, status, request);
    }

    /** Names the field as the client wrote it in the JSON (credit_card), not as the Java property. */
    private static void addError(Map<String, String> errors, String name, MessageSourceResolvable error) {
        errors.put(JSON_NAMES.translate(name), error.getDefaultMessage());
    }
}
