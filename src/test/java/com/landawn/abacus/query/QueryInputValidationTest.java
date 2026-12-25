package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.entity.Account;

/** Argument validation and omission rules for query inputs. */
public class QueryInputValidationTest extends TestBase {
    @Test
    void testInsertBeanOmitsNullProperties() {
        final Account account = new Account();
        account.setFirstName("Ada");

        final String sql = PSC.insert(account).into("account").build().query();

        assertTrue(sql.contains("first_name"), sql);
        assertFalse(sql.contains("last_name"), sql);
        assertFalse(sql.contains("email"), sql);
    }

    @Test
    void testBlankSqlFragmentsAreRejectedWithIndexedNames() {
        final IllegalArgumentException orderBy = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("account").orderBy("id", " "));
        assertEquals("propOrColumnNames[1] must not be null, empty, or blank", orderBy.getMessage());

        final IllegalArgumentException groupBy = assertThrows(IllegalArgumentException.class,
                () -> PSC.select("id").from("account").groupBy(List.of("id", "\t")));
        assertEquals("propOrColumnNames[1] must not be null, empty, or blank", groupBy.getMessage());

        final Map<String, Object> props = new LinkedHashMap<>();
        props.put(" ", 1);
        props.put("firstName", "Ada");
        final IllegalArgumentException insert = assertThrows(IllegalArgumentException.class, () -> PSC.insert(props));
        assertEquals("Key in props must not be null, empty, or blank", insert.getMessage());
    }

    @Test
    void testSelectionExcludedNamesTreatsNullAsIdentity() {
        final Selection bare = Selection.builder(Account.class).build();
        final Selection alsoBare = Selection.builder(Account.class).build();
        final Selection excluded = Selection.builder(Account.class).excludedPropNames(Set.of("gui")).build();

        assertEquals(bare, alsoBare);
        assertEquals(bare.hashCode(), alsoBare.hashCode());
        assertNotEquals(bare, excluded);
        assertNotEquals(excluded, bare);
    }

    @Test
    void testDynamicQueryRejectsBlankSelectFragments() {
        final IllegalArgumentException element = assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(List.of("id", " ")));
        assertEquals("Element in columns must not be null, empty, or blank", element.getMessage());

        final Map<String, String> blankKey = new LinkedHashMap<>();
        blankKey.put(" ", "alias");
        final IllegalArgumentException key = assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(blankKey));
        assertEquals("Key in columnAliases must not be null, empty, or blank", key.getMessage());

        final Map<String, String> blankValue = new LinkedHashMap<>();
        blankValue.put("id", " ");
        final IllegalArgumentException value = assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(blankValue));
        assertEquals("Value in columnAliases must not be null, empty, or blank", value.getMessage());
    }
}
