package com.example.aichatbot.dto;

import org.springframework.data.domain.Page;

import java.util.List;

/**
 * Stable pagination envelope for list endpoints. {@code page} is 1-based in the API
 * (Spring's {@code Pageable} is 0-based and converted in the service layer).
 *
 * @param content       items on this page
 * @param page          current page number (1-based)
 * @param size          maximum number of items per page
 * @param totalElements total number of items across all pages
 * @param totalPages    total number of pages
 * @param last          true when this is the last page
 */
public record PageResponse<T>(
        List<T> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean last
) {

    public static <T> PageResponse<T> of(Page<T> page, int oneBasedPage) {
        return new PageResponse<>(
                page.getContent(),
                oneBasedPage,
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages(),
                page.isLast());
    }
}
