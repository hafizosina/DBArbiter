package com.dbadmin.ui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How functions are labelled in the navigator's Functions folder. */
class NavNodeTest {

    @Test
    void functionShowsItsArgumentsAndResult() {
        assertEquals("add(a integer, b integer) → integer",
                NavNode.functionLabel(List.of("add", "FUNCTION", "a integer, b integer", "integer", "1")));
        assertEquals("now() → timestamp", NavNode.functionLabel(List.of("now", "FUNCTION", "", "timestamp", "2")));
    }

    @Test
    void procedureHasNoResult() {
        assertEquals("p(IN x integer)", NavNode.functionLabel(List.of("p", "PROCEDURE", "IN x integer", "", "3")));
    }
}
