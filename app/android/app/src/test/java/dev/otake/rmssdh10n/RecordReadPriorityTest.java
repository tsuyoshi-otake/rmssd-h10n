package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class RecordReadPriorityTest {
    private final List<String> calls = new ArrayList<>();
    private final List<String> lines = new ArrayList<>();

    private RecordReadPriority priority(boolean accepted) {
        return new RecordReadPriority(() -> { calls.add("raise"); return accepted; },
                () -> calls.add("lower"), lines::add);
    }

    @Test public void theLinkIsRaisedOnceTheH10Answers() {
        RecordReadPriority p = priority(true);
        assertEquals(Collections.emptyList(), calls);   // nothing while the request goes out
        p.packet();
        p.packet();
        p.packet();
        assertEquals(Collections.singletonList("raise"), calls);
        assertEquals(Collections.singletonList(
                "high-priority link for the H10 record read: requested"), lines);
        p.end();
        p.end();
        assertEquals(Arrays.asList("raise", "lower"), calls);
    }

    @Test public void aReadWithoutAnyAnswerLeavesTheLinkAlone() {
        RecordReadPriority p = priority(true);
        p.end();
        p.packet();   // a packet the SDK delivers after the end
        assertEquals(Collections.emptyList(), calls);
        assertEquals(Collections.emptyList(), lines);
    }

    @Test public void aRefusedRequestIsLogged() {
        priority(false).packet();
        assertEquals(Collections.singletonList(
                "high-priority link for the H10 record read: request refused"), lines);
    }

    @Test public void aFailingRequestDoesNotReachTheSdkThread() {
        RecordReadPriority p = new RecordReadPriority(
                () -> { throw new SecurityException("revoked"); },
                () -> calls.add("lower"), lines::add);
        p.packet();
        assertEquals(Collections.singletonList(
                "high-priority link for the H10 record read: failed: SecurityException"), lines);
        p.end();
        assertEquals(Collections.singletonList("lower"), calls);
    }
}
