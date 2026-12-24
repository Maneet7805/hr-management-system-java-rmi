package com.bhel.hrm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bhel.hrm.common.HRMService;
import java.lang.reflect.Proxy;
import java.rmi.ConnectException;
import java.rmi.ConnectIOException;
import java.rmi.NoSuchObjectException;
import java.rmi.RemoteException;
import java.rmi.ServerError;
import java.rmi.ServerException;
import java.rmi.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ResilientServiceTest {

    /** Builds a stub whose calls bump the counter and then throw the given failure, if any. */
    private static HRMService stub(AtomicInteger calls, Throwable failure) {
        return (HRMService) Proxy.newProxyInstance(HRMService.class.getClassLoader(),
                new Class<?>[] {HRMService.class}, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return method.invoke(new Object(), args);
                    }
                    calls.incrementAndGet();
                    if (failure != null) {
                        throw failure;
                    }
                    return null;
                });
    }

    static Stream<RemoteException> callNeverRanFailures() {
        return Stream.of(
                new ConnectException("refused"),
                new ConnectIOException("cannot open connection"),
                new NoSuchObjectException("stale stub"),
                new UnknownHostException("no such host"));
    }

    @ParameterizedTest
    @MethodSource("callNeverRanFailures")
    void writeIsRetriedWhenTheCallNeverRan(RemoteException failure) throws Exception {
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        List<Long> waits = new ArrayList<>();
        HRMService first = stub(firstCalls, failure);
        HRMService second = stub(secondCalls, null);
        AtomicInteger connects = new AtomicInteger();
        HRMService service = ResilientService.create(() -> {
            if (connects.incrementAndGet() == 1) {
                return first;
            }
            return second;
        }, new long[] {1, 2}, waits::add);

        service.logout("token");

        assertEquals(1, firstCalls.get(), "the first attempt must run once");
        assertEquals(1, secondCalls.get(), "a write must be retried when the call never ran");
        assertEquals(2, connects.get(), "the failed stub must be dropped before reconnecting");
        assertEquals(List.of(1L), waits, "one pause must sit between the two attempts");
    }

    @ParameterizedTest
    @MethodSource("callNeverRanFailures")
    void writeOnGenericRemoteExceptionIsNotRetried(RemoteException failure) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        if (failure instanceof ConnectException || failure instanceof ConnectIOException
                || failure instanceof NoSuchObjectException || failure instanceof UnknownHostException) {
            failure = new RemoteException("reply lost", failure);
        }
        HRMService stub = stub(calls, failure);
        List<Long> waits = new ArrayList<>();
        HRMService service = ResilientService.create(() -> stub, new long[] {1, 2}, waits::add);

        assertThrows(RemoteException.class, () -> service.logout("token"));

        assertEquals(1, calls.get(), "a write must not be repeated when the reply was lost");
        assertTrue(waits.isEmpty(), "no pause must happen when a write is not retried");
    }

    @Test
    void loginOnGenericRemoteExceptionIsNotRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HRMService stub = stub(calls, new RemoteException("reply lost"));
        List<Long> waits = new ArrayList<>();
        HRMService service = ResilientService.create(() -> stub, new long[] {1, 2}, waits::add);

        assertThrows(RemoteException.class, () -> service.login("IC001", "secret"));

        assertEquals(1, calls.get(), "login must not be repeated when the reply was lost");
        assertTrue(waits.isEmpty(), "no pause must happen when login is not retried");
    }

    @ParameterizedTest
    @MethodSource("callNeverRanFailures")
    void loginIsRetriedWhenTheCallNeverRan(RemoteException failure) throws Exception {
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        List<Long> waits = new ArrayList<>();
        HRMService first = stub(firstCalls, failure);
        HRMService second = stub(secondCalls, null);
        AtomicInteger connects = new AtomicInteger();
        HRMService service = ResilientService.create(() -> {
            if (connects.incrementAndGet() == 1) {
                return first;
            }
            return second;
        }, new long[] {1}, waits::add);

        service.login("IC001", "secret");

        assertEquals(1, firstCalls.get(), "the first attempt must run once");
        assertEquals(1, secondCalls.get(), "login must be retried when the call never ran");
        assertEquals(2, connects.get(), "the failed stub must be dropped before reconnecting");
    }

    @Test
    void readIsRetriedOnGenericRemoteException() throws Exception {
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        HRMService first = stub(firstCalls, new RemoteException("reply lost"));
        HRMService second = stub(secondCalls, null);
        AtomicInteger connects = new AtomicInteger();
        List<Long> waits = new ArrayList<>();
        HRMService service = ResilientService.create(() -> {
            if (connects.incrementAndGet() == 1) {
                return first;
            }
            return second;
        }, new long[] {1}, waits::add);

        service.ping();

        assertEquals(1, firstCalls.get());
        assertEquals(1, secondCalls.get(), "a read must be retried after a RemoteException");
    }

    static Stream<RemoteException> serverFailures() {
        return Stream.of(
                new ServerException("server could not finish"),
                new ServerError("server error", new Error("boom")));
    }

    @ParameterizedTest
    @MethodSource("serverFailures")
    void serverFailureIsNotRetriedAndKeepsTheStub(RemoteException failure) {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger connects = new AtomicInteger();
        HRMService stub = stub(calls, failure);
        List<Long> waits = new ArrayList<>();
        HRMService service = ResilientService.create(() -> {
            connects.incrementAndGet();
            return stub;
        }, new long[] {1, 2}, waits::add);

        assertSame(failure, assertThrows(RemoteException.class, () -> service.ping()));
        assertSame(failure, assertThrows(RemoteException.class, () -> service.logout("token")));

        assertEquals(2, calls.get(), "neither call may be retried");
        assertEquals(1, connects.get(), "the stub must not be dropped after a server failure");
        assertTrue(waits.isEmpty(), "no pause must happen for a server failure");
    }

    @Test
    void serverFailureHasItsOwnUserMessage() {
        String expected = "The server could not complete this request. Please try again.";

        assertEquals(expected, ErrorMessages.forUser(new ServerException("details")));
        assertEquals(expected, ErrorMessages.forUser(new ServerError("details", new Error("boom"))));
    }

    @Test
    void connectFailureStillUsesTheConnectionLostMessage() {
        assertEquals("The connection to the HR server was lost. "
                        + "If you were saving something, check whether it was saved before trying again.",
                ErrorMessages.forUser(new ConnectException("refused")));
    }
}
