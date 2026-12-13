package com.example.mate.exception;

import com.example.common.exception.BadRequestBusinessException;

public class InvalidPartySearchQueryException extends BadRequestBusinessException {

    public InvalidPartySearchQueryException() {
        super("INVALID_PARTY_SEARCH_QUERY", "검색어는 비어 있을 수 없습니다.");
    }
}
