package com.mcit.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

class LawActivityLogTest {
    @Test
    void usesSequenceWhenAvailableAndRecordIdOtherwise() {
        assertEquals("sequence number: 42", LawController.logIdentifier(42L, 8L, null));
        assertEquals("record ID: 8 and collection: 1404", LawController.logIdentifier(null, 8L, "1404"));
        assertEquals("record ID: 8", LawController.logIdentifier(null, 8L, null));
    }
}
