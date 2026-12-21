package me.cortex.voxy.client.core;

import java.util.Locale;

import static org.lwjgl.opengl.GL41C.*;

/** At most one in-flight elapsed query. Do not stall the GPU or nest a host query. */
final class Gl41Timer implements AutoCloseable {
    private int query;
    private boolean pending, unsupported;
    private long nanoseconds = -1;

    boolean begin() {
        if (unsupported) return false;
        if (query == 0) {
            if (glGetQueryi(GL_TIME_ELAPSED, GL_QUERY_COUNTER_BITS) == 0) {
                unsupported = true;
                return false;
            }
            query = glGenQueries();
        }
        if (pending) {
            if (glGetQueryObjecti(query, GL_QUERY_RESULT_AVAILABLE) == 0) return false;
            nanoseconds = glGetQueryObjectui64(query, GL_QUERY_RESULT);
            pending = false;
        }
        if (glGetQueryi(GL_TIME_ELAPSED, GL_CURRENT_QUERY) != 0) return false;
        glBeginQuery(GL_TIME_ELAPSED, query);
        return true;
    }

    void end() {
        glEndQuery(GL_TIME_ELAPSED);
        pending = true;
    }

    String status() {
        if (unsupported) return "timer unavailable";
        return nanoseconds < 0 ? "waiting for query" : String.format(Locale.ROOT, "%.2f ms", nanoseconds / 1e6);
    }

    @Override
    public void close() {
        if (query != 0) glDeleteQueries(query);
        query = 0;
        pending = false;
    }
}
