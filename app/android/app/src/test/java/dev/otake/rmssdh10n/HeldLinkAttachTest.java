package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import dev.otake.rmssdh10n.HeldLinkAttach.Outcome;

/** #37: what the SDK's session must look like before it dials a link the phone already holds. */
public class HeldLinkAttachTest {
    private static final String NAME = "Polar H10 00000000";   // synthetic device ID

    /** One SDK session; a new one has no model yet, which the SDK treats as connectable. */
    private static final class FakeSession implements HeldLinkAttach.Session {
        final List<String> calls = new ArrayList<>();
        boolean closed = true;
        String model = "";
        boolean advertisesService;   // a 16-bit service entry in its advertisement data
        boolean parsesNames = true;

        @Override public boolean closed() { return closed; }
        @Override public String model() { return model; }
        @Override public void adoptName(String name) {
            calls.add("adoptName " + name);
            if (parsesNames) model = "H10";
        }
        /** The SDK's rule: a session with a parsed device ID needs a listed service. */
        @Override public boolean connectable() { return model.isEmpty() || advertisesService; }
        @Override public void markConnectable() {
            calls.add("markConnectable");
            advertisesService = true;
        }
    }

    private static final class FakeSessions implements HeldLinkAttach.Sessions {
        FakeSession session;
        int created;

        FakeSessions(FakeSession session) { this.session = session; }
        @Override public HeldLinkAttach.Session existing() { return session; }
        @Override public HeldLinkAttach.Session obtain() {
            if (session == null) { session = new FakeSession(); created++; }
            return session;
        }
    }

    private static List<String> calls(String... names) { return Arrays.asList(names); }

    /** A new process has no session; the SDK would otherwise wait for an advertisement. */
    @Test public void aNewProcessGetsADialableSessionThatKnowsItsModel() {
        FakeSessions sdk = new FakeSessions(null);
        assertEquals(Outcome.READY, HeldLinkAttach.prepare(sdk, NAME));
        assertEquals(1, sdk.created);
        assertEquals("H10", sdk.session.model());
        assertTrue(sdk.session.connectable());
        assertEquals(calls("adoptName " + NAME, "markConnectable"), sdk.session.calls);
    }

    /** After a disconnect the SDK keeps the model but drops the advertisement data. */
    @Test public void aSessionWaitingForAFreshAdvertisementIsMadeConnectable() {
        FakeSession stale = new FakeSession();
        stale.model = "H10";
        assertEquals(Outcome.READY, HeldLinkAttach.prepare(new FakeSessions(stale), NAME));
        assertEquals(calls("markConnectable"), stale.calls);
        assertTrue(stale.connectable());
    }

    /** A session made from an advertisement without a name still needs the model. */
    @Test public void aSessionWithoutAModelTakesItFromThePhoneName() {
        FakeSession nameless = new FakeSession();
        FakeSessions sdk = new FakeSessions(nameless);
        assertEquals(Outcome.READY, HeldLinkAttach.prepare(sdk, NAME));
        assertEquals(0, sdk.created);
        assertEquals(calls("adoptName " + NAME, "markConnectable"), nameless.calls);
    }

    @Test public void aUsableSessionIsNotModified() {
        FakeSession ready = new FakeSession();
        ready.model = "H10";
        ready.advertisesService = true;
        assertEquals(Outcome.READY, HeldLinkAttach.prepare(new FakeSessions(ready), null));
        assertEquals(Collections.emptyList(), ready.calls);
    }

    @Test public void aSessionThatIsNotClosedIsLeftAlone() {
        FakeSession busy = new FakeSession();
        busy.closed = false;
        assertEquals(Outcome.BUSY, HeldLinkAttach.prepare(new FakeSessions(busy), NAME));
        assertEquals(Collections.emptyList(), busy.calls);
    }

    /** Without a Polar name a new session would be dialled with H10 recording switched off. */
    @Test public void withoutAPolarNameNoSessionIsCreated() {
        for (String name : new String[] { null, "", "H10", "Polar", "Polar H10", "Other H10 00000000" }) {
            FakeSessions sdk = new FakeSessions(null);
            assertEquals(String.valueOf(name), Outcome.NO_NAME, HeldLinkAttach.prepare(sdk, name));
            assertEquals(String.valueOf(name), 0, sdk.created);
        }
    }

    @Test public void aSessionWithoutAModelAndWithoutAPolarNameIsNotModified() {
        FakeSession nameless = new FakeSession();
        assertEquals(Outcome.NO_NAME, HeldLinkAttach.prepare(new FakeSessions(nameless), null));
        assertEquals(Collections.emptyList(), nameless.calls);
    }

    @Test public void aNameTheSdkDoesNotParseIsNotReportedReady() {
        FakeSession odd = new FakeSession();
        odd.parsesNames = false;
        assertEquals(Outcome.NO_NAME, HeldLinkAttach.prepare(new FakeSessions(odd), NAME));
        assertFalse(odd.calls.contains("markConnectable"));
    }
}
