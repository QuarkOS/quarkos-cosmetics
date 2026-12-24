package dev.quarkos.cosmetics.render;

import dev.quarkos.cosmetics.model.Slot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.helpers.MessageFormatter;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChickDrawLoggingTest {
    private static final String HARNESS_PROP = "quarkos_cosmetics.harness";
    private String previousHarness;

    @BeforeEach
    void setUp() {
        previousHarness = System.getProperty(HARNESS_PROP);
        System.clearProperty(HARNESS_PROP);
        Chick.resetDrawTracking();
    }

    @AfterEach
    void tearDown() {
        if (previousHarness == null) {
            System.clearProperty(HARNESS_PROP);
        } else {
            System.setProperty(HARNESS_PROP, previousHarness);
        }
        Chick.resetDrawTracking();
    }

    @Test
    void guardIsFalseInProductionModeAndTrueInHarnessOrDebugMode() {
        RecordingLogger infoOnly = new RecordingLogger(false);
        RecordingLogger debugEnabled = new RecordingLogger(true);

        assertFalse(Chick.shouldLogDraws(infoOnly.proxy));
        assertTrue(Chick.shouldLogDraws(debugEnabled.proxy));

        System.setProperty(HARNESS_PROP, "false");
        assertFalse(Chick.shouldLogDraws(infoOnly.proxy));

        System.setProperty(HARNESS_PROP, "true");
        assertTrue(Chick.shouldLogDraws(infoOnly.proxy));
        assertTrue(Chick.shouldLogDraws(debugEnabled.proxy));
    }

    @Test
    void emitsNoLogsAcrossChangingAgesInProductionMode() {
        RecordingLogger logger = new RecordingLogger(false);

        Chick.noteSubmit(logger.proxy, Slot.HAT, 1.0f, false);
        Chick.notePaint(logger.proxy, 24);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 1.5f, false);
        Chick.notePaint(logger.proxy, 24);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 1.5f, false);
        Chick.notePaint(logger.proxy, 24);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 2.0f, false);
        Chick.notePaint(logger.proxy, 24);

        assertTrue(logger.infoMessages.isEmpty(), "Expected zero INFO logs in production mode");
        assertTrue(logger.debugMessages.isEmpty(), "Expected zero DEBUG logs in production mode");
    }

    @Test
    void preservesInfoCountsAndDuplicateLogsInHarnessMode() {
        System.setProperty(HARNESS_PROP, "true");
        RecordingLogger logger = new RecordingLogger(false);

        Chick.noteSubmit(logger.proxy, Slot.HAT, 10.0f, false);
        Chick.notePaint(logger.proxy, 24);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 10.0f, false);
        Chick.notePaint(logger.proxy, 24);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 10.5f, false);
        Chick.notePaint(logger.proxy, 24);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 11.0f, false);

        assertTrue(logger.debugMessages.isEmpty(), "Harness mode should log at INFO, not DEBUG");
        assertTrue(logger.infoMessages.stream().anyMatch(m -> m.startsWith("chick second submit ")));
        assertTrue(logger.infoMessages.stream().anyMatch(m -> m.startsWith("chick second paint quads=24 submits=2 ")));
        assertTrue(logger.infoMessages.stream().anyMatch(m -> m.startsWith("chick draws 2 ")));
        assertTrue(logger.infoMessages.stream().anyMatch(m -> m.startsWith("chick draws 1 ")));
    }

    @Test
    void routesDebugOnlyOutputToDebugWithoutInfoEvents() {
        RecordingLogger logger = new RecordingLogger(true);

        Chick.noteSubmit(logger.proxy, Slot.SHOULDER_LEFT, 3.0f, false);
        Chick.notePaint(logger.proxy, 16);
        Chick.noteSubmit(logger.proxy, Slot.SHOULDER_LEFT, 3.0f, false);
        Chick.notePaint(logger.proxy, 16);
        Chick.noteSubmit(logger.proxy, Slot.SHOULDER_LEFT, 3.5f, false);

        assertTrue(logger.infoMessages.isEmpty(), "Debug-only mode must not emit INFO logs");
        assertTrue(logger.debugMessages.stream().anyMatch(m -> m.startsWith("chick second submit ")));
        assertTrue(logger.debugMessages.stream().anyMatch(m -> m.startsWith("chick second paint quads=16 submits=2 ")));
        assertTrue(logger.debugMessages.stream().anyMatch(m -> m.startsWith("chick draws 2 ")));
    }

    @Test
    void resetsStaleCountersWhenDebugTogglesOrAgeChangesWithoutPaint() {
        RecordingLogger logger = new RecordingLogger(true);

        // Submit without paint, then advance age: counters must reset so next frame does not report a second submit.
        Chick.noteSubmit(logger.proxy, Slot.HAT, 5.0f, false);
        Chick.noteSubmit(logger.proxy, Slot.HAT, 6.0f, false);
        assertEquals(0, logger.debugMessages.size());

        // Paint on frame 6.0, toggle debug off on frame 7.0, then toggle back on at frame 8.0: no stale flush.
        Chick.notePaint(logger.proxy, 12);
        logger.debugEnabled = false;
        Chick.noteSubmit(logger.proxy, Slot.HAT, 7.0f, false);
        Chick.notePaint(logger.proxy, 12);

        logger.debugEnabled = true;
        Chick.noteSubmit(logger.proxy, Slot.HAT, 8.0f, false);

        assertTrue(logger.infoMessages.isEmpty());
        assertTrue(logger.debugMessages.isEmpty(), "Stale counters from before debug was disabled must not flush");
    }

    private static final class RecordingLogger {
        boolean debugEnabled;
        final List<String> infoMessages = new ArrayList<>();
        final List<String> debugMessages = new ArrayList<>();
        final Logger proxy;

        RecordingLogger(boolean debugEnabled) {
            this.debugEnabled = debugEnabled;
            this.proxy = (Logger) Proxy.newProxyInstance(
                    Logger.class.getClassLoader(),
                    new Class<?>[]{Logger.class},
                    (p, method, args) -> {
                        String name = method.getName();
                        if ("isDebugEnabled".equals(name)) {
                            return this.debugEnabled;
                        }
                        if ("isInfoEnabled".equals(name)) {
                            return true;
                        }
                        if ("info".equals(name) && args != null && args.length > 0 && args[0] instanceof String fmt) {
                            infoMessages.add(format(fmt, args));
                            return null;
                        }
                        if ("debug".equals(name) && args != null && args.length > 0 && args[0] instanceof String fmt) {
                            debugMessages.add(format(fmt, args));
                            return null;
                        }
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        if ("getName".equals(name)) {
                            return "quarkos_cosmetics";
                        }
                        return null;
                    }
            );
        }

        private static String format(String fmt, Object[] args) {
            if (args.length == 1) {
                return fmt;
            }
            if (args.length == 2 && args[1] instanceof Object[] varargs) {
                return MessageFormatter.arrayFormat(fmt, varargs).getMessage();
            }
            Object[] rest = new Object[args.length - 1];
            System.arraycopy(args, 1, rest, 0, rest.length);
            return MessageFormatter.arrayFormat(fmt, rest).getMessage();
        }
    }
}
