package com.tomato.live.common.error;

import java.util.List;

/**
 * Standard error response payload returned by {@link GlobalExceptionHandler}.
 */
public record ApiErrorResponse(
        String code,
        String message,
        List<String> details,
        String timestamp,
        String path
) {
}
