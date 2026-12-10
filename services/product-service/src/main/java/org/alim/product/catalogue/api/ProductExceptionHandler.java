package org.alim.product.catalogue.api;

import java.util.List;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import org.alim.common.web.GlobalExceptionHandler.FieldViolation;
import org.alim.common.web.ProblemDetails;
import org.alim.product.catalogue.domain.DuplicateSkuException;
import org.alim.product.catalogue.domain.InvalidProductException;
import org.alim.product.catalogue.domain.InvalidProductPriceException;
import org.alim.product.catalogue.domain.ProductNotFoundException;
import org.alim.product.catalogue.domain.ProductStateException;
import org.alim.product.shared.domain.DomainException;
import org.alim.product.shared.domain.InvalidMoneyException;
import org.alim.product.shared.domain.InvalidSkuException;

/**
 * Maps the catalogue's domain exceptions to ProblemDetails, using each exception's stable {@code code()}. Framework,
 * validation ({@code 400 VALIDATION_ERROR}), security and catch-all errors come from the common module's advice.
 * <p>
 * {@code 400} means the request is malformed (Bean Validation); {@code 422} means it is well-formed but a business rule
 * rejects a value. Both carry {@code errors[]} with {@code field} and {@code message}.
 */
@RestControllerAdvice(basePackageClasses = ProductController.class)
@Order(0)
public class ProductExceptionHandler {

    @ExceptionHandler(ProductNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(ProductNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, exception);
    }

    @ExceptionHandler({ProductStateException.class, DuplicateSkuException.class})
    public ResponseEntity<ProblemDetail> handleConflict(DomainException exception) {
        return problem(HttpStatus.CONFLICT, exception);
    }

    @ExceptionHandler({
            InvalidProductException.class,
            InvalidProductPriceException.class,
            InvalidSkuException.class,
            InvalidMoneyException.class
    })
    public ResponseEntity<ProblemDetail> handleInvalid(DomainException exception) {

        ResponseEntity<ProblemDetail> response = problem(HttpStatus.UNPROCESSABLE_CONTENT, exception);
        response.getBody().setProperty(
                "errors", List.of(new FieldViolation(field(exception), exception.getMessage())));

        return response;
    }

    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ProblemDetail> handleConcurrentUpdate(ObjectOptimisticLockingFailureException exception) {

        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ProblemDetails.of(
                        HttpStatus.CONFLICT,
                        "CONCURRENT_MODIFICATION",
                        "The product was modified by another request, please retry"
                ));
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, DomainException exception) {
        return ResponseEntity
                .status(status)
                .body(ProblemDetails.of(status, exception.code(), exception.getMessage()));
    }

    private static String field(DomainException exception) {

        return switch (exception) {
            case InvalidProductException invalid -> invalid.field();
            case InvalidSkuException ignored -> "sku";
            default -> "price";
        };
    }
}
