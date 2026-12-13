package com.Anagh_Goel.gatekeeper.analytics.dto.responseDto;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.List;

@Getter
@AllArgsConstructor
public class PagedAccessEventsResponse {

    private List<AccessEventResponse> content;
    private int page;
    private int size;
    private long totalElements;
    private int totalPages;
}
