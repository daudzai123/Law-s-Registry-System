package com.mcit.service;

import java.util.Set;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

public enum RequestPages {
    LAWS(Set.of("id", "titleEng", "titlePs", "titleDr", "publishDate", "sequenceNumber",
            "type", "status", "createDate", "updateDate", "isPublic", "collection")),
    USERS(Set.of("id", "username", "firstname", "lastname", "fathername", "role", "email",
            "phone", "nid", "position", "isActive", "createDate", "updateDate")),
    LOGS(Set.of("id", "entityName", "action", "content", "timestamp", "userName", "recordId", "ipAddress"));

    private final Set<String> fields;

    RequestPages(Set<String> fields) {
        this.fields = fields;
    }

    public PageRequest page(int page, int size, String... order) {
        if (page < 0 || size < 1 || size > 500 || (long) page * size > Integer.MAX_VALUE
                || order == null || order.length != 2 || order[0] == null || order[1] == null || !fields.contains(order[0])) {
            throw new IllegalArgumentException();
        }
        Sort sort = Sort.by(Sort.Direction.fromString(order[1]), order[0]);
        if (this == LAWS) sort = sort.and(Sort.by(Sort.Direction.DESC, "id"));
        return PageRequest.of(page, size, sort);
    }
}
