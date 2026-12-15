package prebake.nativeimage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The combinations and exception handling of Fabric API's generated loop invokers (CombinedInvokerFactory). */
class NativeLoopInvokerTest {
    interface Notify {
        void run(List<String> log, String name);
    }

    interface Query {
        String get(String key);
    }

    interface Check {
        boolean test(int value);
    }

    interface Chain {
        int apply(String label, int value);
    }

    private final List<Throwable> logged = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private <T> T loop(Class<T> type, String mode, Object pass, int threaded, String exceptions, Object... listeners) {
        Method method = type.getMethods()[0];
        Object[] array = (Object[]) java.lang.reflect.Array.newInstance(type, listeners.length);
        System.arraycopy(listeners, 0, array, 0, listeners.length);
        return (T) NativeLoopInvoker.create(type, method, mode, pass, threaded, exceptions, (e, l) -> logged.add(e), array);
    }

    @Test
    void voidCallsEveryListenerInOrder() {
        List<String> log = new ArrayList<>();
        Notify invoker = loop(Notify.class, "VOID", null, -1, "PROPAGATE",
                (Notify) (l, n) -> l.add("a:" + n), (Notify) (l, n) -> l.add("b:" + n));
        invoker.run(log, "x");
        assertEquals(List.of("a:x", "b:x"), log);
    }

    @Test
    void emptyLoopsReturnTheNeutralResult() {
        loop(Notify.class, "VOID", null, -1, "PROPAGATE").run(new ArrayList<>(), "x");
        assertNull(loop(Query.class, "SHORT_CIRCUIT", null, -1, "PROPAGATE").get("k"));
        assertTrue(loop(Check.class, "ALL_MATCH", null, -1, "PROPAGATE").test(1));
        assertFalse(loop(Check.class, "ANY_MATCH", null, -1, "PROPAGATE").test(1));
        assertEquals(5, loop(Chain.class, "CHAIN", null, 1, "PROPAGATE").apply("l", 5));
    }

    @Test
    void shortCircuitReturnsTheFirstNonPassResult() {
        List<String> called = new ArrayList<>();
        Query invoker = loop(Query.class, "SHORT_CIRCUIT", null, -1, "PROPAGATE",
                (Query) k -> { called.add("a"); return null; },
                (Query) k -> { called.add("b"); return "found " + k; },
                (Query) k -> { called.add("c"); return "late"; });
        assertEquals("found k", invoker.get("k"));
        assertEquals(List.of("a", "b"), called);
    }

    @Test
    void storedPassValuesCompareByIdentity() {
        String pass = new String("PASS");
        Query invoker = loop(Query.class, "SHORT_CIRCUIT", pass, -1, "PROPAGATE",
                (Query) k -> pass, (Query) k -> new String("PASS"));
        String result = invoker.get("k");
        assertEquals("PASS", result);
        assertFalse(result == pass, "an equal but different object is not the pass value");
        assertSame(pass, loop(Query.class, "SHORT_CIRCUIT", pass, -1, "PROPAGATE", (Query) k -> pass).get("k"));
    }

    @Test
    void booleanShortCircuitStopsOnTheOtherValue() {
        List<Integer> called = new ArrayList<>();
        Check stopOnFalse = loop(Check.class, "SHORT_CIRCUIT", Boolean.TRUE, -1, "PROPAGATE",
                (Check) v -> { called.add(1); return true; }, (Check) v -> { called.add(2); return false; }, (Check) v -> { called.add(3); return true; });
        assertFalse(stopOnFalse.test(0));
        assertEquals(List.of(1, 2), called);
    }

    @Test
    void allAndAnyMatchRunEveryListener() {
        List<Integer> called = new ArrayList<>();
        Check all = loop(Check.class, "ALL_MATCH", null, -1, "PROPAGATE",
                (Check) v -> { called.add(1); return false; }, (Check) v -> { called.add(2); return true; });
        assertFalse(all.test(0));
        Check any = loop(Check.class, "ANY_MATCH", null, -1, "PROPAGATE",
                (Check) v -> { called.add(3); return true; }, (Check) v -> { called.add(4); return false; });
        assertTrue(any.test(0));
        assertEquals(List.of(1, 2, 3, 4), called);
    }

    @Test
    void chainThreadsTheResultThroughItsParameter() {
        Chain invoker = loop(Chain.class, "CHAIN", null, 1, "PROPAGATE", (Chain) (l, v) -> v + 1, (Chain) (l, v) -> v * 10);
        assertEquals(60, invoker.apply("l", 5));
    }

    @Test
    void exceptionsPropagateUnwrapped() {
        IllegalStateException thrown = new IllegalStateException("boom");
        Notify invoker = loop(Notify.class, "VOID", null, -1, "PROPAGATE", (Notify) (l, n) -> { throw thrown; });
        assertSame(thrown, assertThrows(IllegalStateException.class, () -> invoker.run(new ArrayList<>(), "x")));
    }

    @Test
    void suppressedListenersCountAsPass() {
        Query invoker = loop(Query.class, "SHORT_CIRCUIT", null, -1, "SUPPRESS_AND_LOG",
                (Query) k -> { throw new IllegalStateException("first"); }, (Query) k -> "second");
        assertEquals("second", invoker.get("k"));
        assertEquals(1, logged.size());

        Chain chain = loop(Chain.class, "CHAIN", null, 1, "SUPPRESS",
                (Chain) (l, v) -> v + 1, (Chain) (l, v) -> { throw new RuntimeException(); }, (Chain) (l, v) -> v * 2);
        assertEquals(12, chain.apply("l", 5));
    }

    @Test
    void addSuppressedRunsEveryoneThenThrowsTheFirst() {
        List<String> log = new ArrayList<>();
        IllegalStateException first = new IllegalStateException("first");
        IllegalArgumentException second = new IllegalArgumentException("second");
        Notify invoker = loop(Notify.class, "VOID", null, -1, "ADD_SUPPRESSED",
                (Notify) (l, n) -> { throw first; }, (Notify) (l, n) -> l.add("ran"), (Notify) (l, n) -> { throw second; },
                (Notify) (l, n) -> { throw first; });
        assertSame(first, assertThrows(IllegalStateException.class, () -> invoker.run(log, "x")));
        assertEquals(List.of("ran"), log);
        assertArrayEquals(new Throwable[] {second}, first.getSuppressed(), "the repeated instance is not added to itself");
    }

    @Test
    void errorsAlwaysPropagate() {
        Notify invoker = loop(Notify.class, "VOID", null, -1, "SUPPRESS", (Notify) (l, n) -> { throw new AssertionError("err"); });
        assertThrows(AssertionError.class, () -> invoker.run(new ArrayList<>(), "x"));
    }

    @Test
    void listenersCanBeReplaced() {
        Query invoker = loop(Query.class, "SHORT_CIRCUIT", null, -1, "PROPAGATE", (Query) k -> "old");
        NativeLoopInvoker.setListeners(invoker, new Query[] {k -> "new"});
        assertEquals("new", invoker.get("k"));
        assertTrue(invoker.toString().contains(Query.class.getName()));
        assertEquals(invoker, invoker);
    }
}
