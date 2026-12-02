package threatlens.backend;

/** Shared settings. Fields are volatile because the UI thread writes them while worker threads read them. */
public class Settings {
    /**
     * RULE_BASED is the default and always runs. ONLINE_API and AI_ASSIST ADD optional information on top of the
     * local result; if they are not configured or unreachable the local result is still produced.
     */
    public enum Mode { RULE_BASED("Rule-Based"), ONLINE_API("Online API"), AI_ASSIST("AI Assist"); public final String label; Mode(String l) { label = l; } }

    public volatile Mode mode = Mode.RULE_BASED;
    public volatile int timeoutMs = 5000;
    public volatile boolean retry = true;
    /** Low = 0..lowMax, Medium = lowMax+1..mediumMax, High = above. */
    public volatile int lowMax = 30, mediumMax = 60;

    // ---- Sprint 2 ----
    public static final int MAX_POOL_SIZE = 16;
    /** Number of worker threads of the thread pool used for the next analysis run. */
    public volatile int poolSize = 4;
    /** Testing aid: pause (ms) after every rule check so progress and parallelism are visible. 0 = off (normal use). */
    public volatile int demoDelayMs = 0;
    /** Online API / AI are only asked about suspicious inputs (Medium/High) unless this is true. Saves quota and limits data sent out. */
    public volatile boolean externalForAll = false;
}
