// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.governance.ReviewRejectedException;
import io.ontogate.ontology.temporal.TemporalQueryRejectedException;
import io.ontogate.ontology.project.ProjectNotFoundException;
import io.ontogate.ontology.project.RevisionNotFoundException;
import io.ontogate.ontology.publishing.ReleaseRejectedException;
import io.ontogate.ontology.validation.ValidationExecutionException;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.JsonRequestSizeLimitFilter;
import io.ontogate.ontology.security.PayloadTooLargeException;
import io.ontogate.ontology.solution.SolutionNotFoundException;
import io.ontogate.ontology.collaboration.OntologyCollaborationException;
import io.ontogate.ontology.persistence.PersistedJsonSchemaException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final Pattern JACKSON_SOURCE_BOILERPLATE = Pattern.compile(
        "\\s*at\\s*\\[Source:\\s*(?:\\([^)]*\\))?\"?REDACTED[^\\]]*;\\s*line:\\s*(\\d+),\\s*column:\\s*(\\d+)\\]"
    );
    private static final Pattern JACKSON_SOURCE_GENERIC = Pattern.compile(
        "\\s*at\\s*\\[Source:[^\\]]*StreamReadFeature\\.INCLUDE_SOURCE_IN_LOCATION[^\\]]*\\]"
    );
    private final ObjectMapper objectMapper;

    @Autowired
    public ApiExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ApiExceptionHandler() {
        this(new ObjectMapper().findAndRegisterModules());
    }

    @ExceptionHandler(OntologyCollaborationException.class)
    ResponseEntity<Problem> ontologyCollaboration(OntologyCollaborationException error) {
        return problem(HttpStatus.valueOf(error.status()), error.getMessage());
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Problem> accessDenied(AccessDeniedException error) {
        HttpStatus status = HttpStatus.valueOf(error.status());
        return problem(status, error.getMessage());
    }

    @ExceptionHandler(PersistedJsonSchemaException.class)
    ResponseEntity<Problem> persistedJsonSchema(PersistedJsonSchemaException error) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, error.getMessage());
    }

    @ExceptionHandler({ProjectNotFoundException.class, SolutionNotFoundException.class, RevisionNotFoundException.class})
    ResponseEntity<Problem> notFound(RuntimeException error) {
        return problem(HttpStatus.NOT_FOUND, error.getMessage());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<Problem> duplicateKey(DuplicateKeyException error) {
        return problem(HttpStatus.CONFLICT, "Resource conflict: duplicate identifier or version already exists");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Problem> dataIntegrityViolation(DataIntegrityViolationException error) {
        LOG.warn("Data integrity violation rejected with 422: {}",
            error.getMostSpecificCause() != null ? error.getMostSpecificCause().getMessage() : error.getMessage());
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Request payload violates data integrity or character encoding constraints");
    }

    @ExceptionHandler(ChangeSetRejectedException.class)
    ResponseEntity<Problem> changeRejected(ChangeSetRejectedException error) {
        String message = error.getMessage() == null ? "ChangeSet rejected" : error.getMessage();
        HttpStatus status = message.contains("revision conflict") || message.contains("already exists")
            ? HttpStatus.CONFLICT
            : HttpStatus.UNPROCESSABLE_ENTITY;
        return problem(status, message);
    }

    @ExceptionHandler({ReleaseRejectedException.class, ValidationExecutionException.class, MethodArgumentNotValidException.class})
    ResponseEntity<Problem> unprocessable(Exception error) {
        if (error instanceof MethodArgumentNotValidException validationError) {
            String summary = validationError.getBindingResult().getFieldErrors().stream()
                .map(fieldError -> fieldError.getField() + ": " + fieldError.getDefaultMessage())
                .distinct()
                .collect(java.util.stream.Collectors.joining("; "));
            return problem(HttpStatus.UNPROCESSABLE_ENTITY, summary.isBlank() ? "Invalid request payload" : "Validation failed: " + summary);
        }
        String message = error.getMessage() == null ? "Request rejected" : error.getMessage();
        if (error instanceof ReleaseRejectedException && message.contains("not found")) {
            return problem(HttpStatus.NOT_FOUND, message);
        }
        if (error instanceof ReleaseRejectedException && message.contains("already exists")) {
            return problem(HttpStatus.CONFLICT, message);
        }
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    @ExceptionHandler(TemporalQueryRejectedException.class)
    ResponseEntity<Problem> temporalQuery(TemporalQueryRejectedException error) {
        return problem(HttpStatus.valueOf(error.status()), error.getMessage());
    }

    @ExceptionHandler(ReviewRejectedException.class)
    ResponseEntity<Problem> reviewRejected(ReviewRejectedException error) {
        String message = error.getMessage() == null ? "Review rejected" : error.getMessage();
        HttpStatus status = message.contains("not found")
            ? HttpStatus.NOT_FOUND
            : (message.contains("already exists") || message.contains("already been decided") || message.contains("decision conflict"))
                ? HttpStatus.CONFLICT
                : HttpStatus.UNPROCESSABLE_ENTITY;
        return problem(status, message);
    }

    @ExceptionHandler(PayloadTooLargeException.class)
    ResponseEntity<Problem> payloadTooLarge(PayloadTooLargeException error) {
        String detail = error.getMessage() == null || error.getMessage().isBlank()
            ? "Request payload exceeds the maximum allowed size"
            : error.getMessage();
        return problem(HttpStatus.PAYLOAD_TOO_LARGE, detail);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Problem> maxUploadSizeExceeded(MaxUploadSizeExceededException error) {
        return problem(HttpStatus.PAYLOAD_TOO_LARGE, "Uploaded file exceeds the maximum allowed size");
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<Problem> multipartError(MultipartException error) {
        if (isUploadSizeLimitCause(error)) {
            return problem(HttpStatus.PAYLOAD_TOO_LARGE, "Uploaded multipart payload exceeds the maximum allowed size");
        }
        return problem(HttpStatus.BAD_REQUEST, "Malformed or unreadable multipart request payload");
    }

    private static boolean isUploadSizeLimitCause(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof MaxUploadSizeExceededException) {
                return true;
            }
            String simpleName = cursor.getClass().getSimpleName();
            if (simpleName.contains("SizeLimitExceeded") || simpleName.contains("FileSizeLimitExceeded")) {
                return true;
            }
            if (cursor instanceof IllegalStateException) {
                String msg = cursor.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase(Locale.ROOT);
                    if (lower.contains("sizelimitexceeded")
                        || lower.contains("maximum permitted size")
                        || lower.contains("maximum upload size")
                        || lower.contains("exceeds the configured maximum")
                        || lower.contains("size limit")) {
                        return true;
                    }
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MethodArgumentTypeMismatchException.class,
        MissingServletRequestParameterException.class,
        HandlerMethodValidationException.class,
        ConstraintViolationException.class
    })
    ResponseEntity<Problem> badRequest(Exception error) {
        if (error instanceof MissingServletRequestParameterException missing) {
            return problem(HttpStatus.BAD_REQUEST, "Missing required query parameter: " + missing.getParameterName());
        }
        if (error instanceof MethodArgumentTypeMismatchException mismatch) {
            return problem(HttpStatus.BAD_REQUEST, "Invalid value for parameter '" + mismatch.getName() + "'");
        }
        if (error instanceof HttpMessageNotReadableException readable) {
            PayloadTooLargeException tooLarge = JsonRequestSizeLimitFilter.findPayloadTooLarge(readable);
            if (tooLarge != null) {
                return payloadTooLarge(tooLarge);
            }
            if (readable.getMostSpecificCause() instanceof UnrecognizedPropertyException upe) {
                return problem(HttpStatus.BAD_REQUEST, "Unknown JSON property: " + upe.getPropertyName());
            }
            return problem(HttpStatus.BAD_REQUEST, "Malformed or unreadable JSON request payload");
        }
        return problem(HttpStatus.BAD_REQUEST, "Invalid request parameter or validation constraint");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Problem> unsupportedMediaType(HttpMediaTypeNotSupportedException error) {
        return problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported Content-Type media type");
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<byte[]> notAcceptable(HttpMediaTypeNotAcceptableException error) {
        Problem body = new Problem(
            "about:blank",
            HttpStatus.NOT_ACCEPTABLE.value(),
            HttpStatus.NOT_ACCEPTABLE.getReasonPhrase(),
            "Requested Accept media type is not acceptable",
            Instant.now()
        );
        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(body);
        } catch (JsonProcessingException ignored) {
            payload = ("{\"type\":\"about:blank\",\"status\":406,\"title\":\"Not Acceptable\","
                + "\"detail\":\"Requested Accept media type is not acceptable\",\"timestamp\":\""
                + body.timestamp() + "\"}").getBytes(StandardCharsets.UTF_8);
        }
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(payload);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    ResponseEntity<Problem> routeNotFound(Exception error) {
        return problem(HttpStatus.NOT_FOUND, "Resource not found");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Problem> methodNotAllowed(HttpRequestMethodNotSupportedException error) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        Set<HttpMethod> supported = error.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            builder.allow(supported.toArray(HttpMethod[]::new));
        }
        return builder.body(new Problem(
            "about:blank",
            HttpStatus.METHOD_NOT_ALLOWED.value(),
            HttpStatus.METHOD_NOT_ALLOWED.getReasonPhrase(),
            "HTTP method not allowed",
            Instant.now()
        ));
    }

    @ExceptionHandler(ErrorResponseException.class)
    ResponseEntity<Problem> springErrorResponse(ErrorResponseException error) {
        HttpStatus status = HttpStatus.resolve(error.getStatusCode().value());
        if (status == null) status = HttpStatus.INTERNAL_SERVER_ERROR;
        String detail = error.getBody() != null && error.getBody().getDetail() != null
            ? error.getBody().getDetail()
            : status.getReasonPhrase();
        return problem(status, detail);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Problem> fallback(Exception error) {
        PayloadTooLargeException tooLarge = JsonRequestSizeLimitFilter.findPayloadTooLarge(error);
        if (tooLarge != null) {
            return payloadTooLarge(tooLarge);
        }
        LOG.error("Unhandled API exception", error);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error");
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String detail) {
        String effectiveDetail = status == HttpStatus.NOT_FOUND ? "Resource not found" : sanitizeDetail(detail);
        return ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(new Problem("about:blank", status.value(), status.getReasonPhrase(), effectiveDetail, Instant.now()));
    }

    static String sanitizeDetail(String detail) {
        if (detail == null || !detail.contains("StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION")) {
            return detail;
        }
        String replaced = JACKSON_SOURCE_BOILERPLATE.matcher(detail).replaceAll(" (line $1, column $2)");
        return JACKSON_SOURCE_GENERIC.matcher(replaced).replaceAll("");
    }

    record Problem(String type, int status, String title, String detail, Instant timestamp) {}
}
