package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Limit;

class FiltersCriteriaContractTest extends TestBase {

    @Test
    void testBuilderAcceptsConditionAndLiteralClauseOverloads() {
        final Condition condition = Filters.eq("status", "active");
        assertNotNull(Criteria.builder().where(condition).build());
        assertNotNull(Criteria.builder().where("age > 18").build());

        assertNotNull(Criteria.builder().groupBy(condition).build());
        assertNotNull(Criteria.builder().groupBy("dept", "team").build());
        assertNotNull(Criteria.builder().groupBy("salary", SortDirection.DESC).build());

        final List<String> props = Arrays.asList("year", "month");
        assertNotNull(Criteria.builder().groupBy(props).build());
        assertNotNull(Criteria.builder().groupBy(props, SortDirection.DESC).build());

        final Map<String, SortDirection> orders = new LinkedHashMap<>();
        orders.put("priority", SortDirection.DESC);
        orders.put("date", SortDirection.ASC);
        assertNotNull(Criteria.builder().groupBy(orders).build());

        assertNotNull(Criteria.builder().having(condition).build());
        assertNotNull(Criteria.builder().having("COUNT(*) > 5").build());

        assertNotNull(Criteria.builder().orderByAsc("firstName", "lastName").build());
        assertNotNull(Criteria.builder().orderByAsc(props).build());
        assertNotNull(Criteria.builder().orderByDesc("createdAt", "id").build());
        assertNotNull(Criteria.builder().orderByDesc(props).build());
        assertNotNull(Criteria.builder().orderBy(condition).build());
        assertNotNull(Criteria.builder().orderBy("name", "age").build());
        assertNotNull(Criteria.builder().orderBy("salary", SortDirection.DESC).build());
        assertNotNull(Criteria.builder().orderBy(props).build());
        assertNotNull(Criteria.builder().orderBy(props, SortDirection.DESC).build());
        assertNotNull(Criteria.builder().orderBy(orders).build());

        final Limit limitCond = Filters.limit(10);
        assertNotNull(Criteria.builder().limit(limitCond).build());
        assertNotNull(Criteria.builder().limit(20).build());
        assertNotNull(Criteria.builder().limit(30, 10).build());
        assertNotNull(Criteria.builder().limit("50 OFFSET 100").build());
    }

    @Test
    void testWhereFromEqualityFilter() {
        Criteria criteria = Criteria.builder().where(Filters.equal("status", "active")).build();
        assertNotNull(criteria);
    }

    @Test
    void testWhereFromRawExpression() {
        Criteria criteria = Criteria.builder().where("status = 'active'").build();
        assertNotNull(criteria);
    }

    @Test
    void testGroupByFromSingleColumn() {
        Criteria criteria = Criteria.builder().groupBy("department").build();
        assertNotNull(criteria);
    }

    @Test
    void testHavingFromFilterExpression() {
        Criteria criteria = Criteria.builder().having(Filters.expr("COUNT(*) > 5")).build();
        assertNotNull(criteria);
    }

    @Test
    void testOrderByFromSingleColumn() {
        Criteria criteria = Criteria.builder().orderBy("name").build();
        assertNotNull(criteria);
    }

    @Test
    void testLimitFromCount() {
        Criteria criteria = Criteria.builder().limit(10).build();
        assertNotNull(criteria);
    }
}
