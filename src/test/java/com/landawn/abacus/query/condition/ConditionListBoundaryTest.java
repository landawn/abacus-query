package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.util.NamingPolicy;

class ConditionListBoundaryTest {
    @Test
    void adjacentDollarQuotesProtectAliasesAndQuestionMarksButLeaveJoinConnectorsVisible() {
        for (final String prefix : List.of("$$x$$$$", "$a$x$a$$b$")) {
            final String close = prefix.endsWith("$$") ? "$$" : "$b$";
            final String raw = "FROM t SELECT " + prefix + "?" + close;
            assertEquals(raw, new SubQuery(raw).toString());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(raw + ", ?"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT " + prefix + "unclosed ?"));

            final String item = prefix + "a  as  b" + close + " AS visible";
            assertEquals("SELECT " + item + " FROM t", new SubQuery("t", List.of(item), null).toSql(NamingPolicy.SNAKE_CASE));
            final String table = "f(" + prefix + "' " + close + ") o";
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin(table + " ON o.id = t.id"));
            assertThrows(IllegalArgumentException.class, () -> new Join(table + " USING (id)", new Equal("o.id", 1)));
        }
    }

    @Test
    void typedArraySnapshotsAccommodateClonesOfTheBaseClass() {
        final class EventDate extends Date {
            private static final long serialVersionUID = 1L;

            @Override
            public Date clone() {
                return new Date(getTime());
            }
        }
        final class EventCalendar extends GregorianCalendar {
            private static final long serialVersionUID = 1L;

            @Override
            public GregorianCalendar clone() {
                final GregorianCalendar copy = new GregorianCalendar();
                copy.setTimeInMillis(getTimeInMillis());
                return copy;
            }
        }

        final EventDate[] shared = { new EventDate() };
        shared[0].setTime(1234);
        final Equal equal = new Equal("dates", new EventDate[][] { shared, shared });
        shared[0].setTime(4321);
        final Object[] exposed = (Object[]) equal.propValue();
        assertSame(exposed[0], exposed[1]);
        final Date copy = (Date) ((Object[]) exposed[0])[0];
        assertEquals(new Date(1234), copy);
        copy.setTime(0);
        final Object[] binding = (Object[]) equal.parameters().get(0);
        assertEquals(new Date(1234), ((Object[]) binding[0])[0]);

        final EventCalendar[] calendars = { new EventCalendar() };
        calendars[0].setTimeInMillis(1234);
        final In in = new In("dates", List.of((Object) calendars));
        calendars[0].setTimeInMillis(4321);
        assertEquals(1234, ((GregorianCalendar) ((Object[]) in.parameters().get(0))[0]).getTimeInMillis());
        assertEquals(Date[][].class, new Equal("dates", new Date[][] { { new Date(1234) } }).propValue().getClass());
    }

    @Test
    void rawSortExpressionsRejectEmptyItemsWithoutReplacingPreviousClauses() {
        final Criteria.Builder criteria = Criteria.builder().groupBy("region").orderBy("id");
        for (final String text : List.of(",id", "id,", "id,,name", "id, /* missing */ ,name", "id, -- missing")) {
            final SqlExpression expression = SqlExpression.of(text);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(expression), text);
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(expression), text);
            assertThrows(IllegalArgumentException.class, () -> criteria.orderBy(expression), text);
            assertThrows(IllegalArgumentException.class, () -> criteria.groupBy(expression), text);
        }
        assertEquals(" GROUP BY region ORDER BY id", criteria.build().toString());
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotSortOperand(new OrderBy("id"), Operator.ORDER_BY, text -> text + ","));

        final String keys = "COALESCE(a, b), 'x,,y', [a,,b]";
        assertEquals("ORDER BY " + keys, new OrderBy(SqlExpression.of(keys)).toString());
        assertEquals("GROUP BY " + keys, new GroupBy(SqlExpression.of(keys)).toString());
    }

    @Test
    void projectionCommasInSlashCommentsStayOnTheSameLine() {
        final String projection = "firstName // source, omitted";
        final SubQuery query = new SubQuery("users", projection, null);
        assertEquals(List.of(projection), query.selectPropNames());
        assertEquals("SELECT firstName // source, omitted\n FROM users", query.toString());
        assertEquals("id = (SELECT first_name // source, omitted\n FROM users)", new Equal("id", query).toSql(NamingPolicy.SNAKE_CASE));

        final SubQuery multiline = new SubQuery("users", projection + "\n, lastName", null);
        assertEquals("SELECT firstName // source, omitted\n, lastName FROM users", multiline.toString());

        for (final String item : List.of("'//, text'", "[a//,b]", "id /* //, text */", "id -- //, text")) {
            final SubQuery unambiguous = new SubQuery("users", item + "\n, name", null);
            assertEquals(List.of(item, "name"), unambiguous.selectPropNames());
            assertThrows(IllegalArgumentException.class, () -> new Equal("id", unambiguous));
        }
    }

    @Test
    void staleNameCountCannotForceAnOversizedAllocation() {
        final List<String> expected = List.of("a", "b");
        final Collection<String> names = new AbstractCollection<>() {
            @Override
            public Iterator<String> iterator() {
                return expected.iterator();
            }

            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }
        };
        final SubQuery query = new SubQuery("t", names, null);
        assertEquals(expected, query.selectPropNames());
        assertEquals(expected, new InSubQuery(names, query).propNames());
        assertEquals(expected, new In(names, List.of(List.of(1, 2))).propNames());
        assertEquals(expected, new Using(names).columnNames());
        assertEquals(expected, new CrossJoin(names).joinEntities());
        assertEquals("ORDER BY a, b", new OrderBy(names).toString());
        assertEquals("GROUP BY a, b", new GroupBy(names).toString());
    }
}
