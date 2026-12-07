package org.ethereum.leanpq;

import com.sun.jna.Pointer;
import java.lang.ref.PhantomReference;
import java.lang.ref.ReferenceQueue;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Keeps an opaque native allocation alive for the duration of every native call using it. */
final class NativeHandle implements AutoCloseable {
    private final State state;
    private final Cleanup cleanup;

    NativeHandle(Pointer pointer, Consumer<Pointer> destroyer) {
        state = new State(pointer, destroyer);
        cleanup = new Cleanup(this, state);
    }

    Borrow borrow() {
        return state.borrow();
    }

    @Override
    public void close() {
        try {
            state.run();
        } finally {
            cleanup.clear();
            cleanup.enqueue();
        }
    }

    static final class Borrow implements AutoCloseable {
        private State state;
        private final Pointer pointer;

        private Borrow(State state, Pointer pointer) {
            this.state = state;
            this.pointer = pointer;
        }

        Pointer pointer() {
            return pointer;
        }

        @Override
        public void close() {
            if (state != null) {
                state.release();
                state = null;
            }
        }
    }

    /** Java 8 fallback for handles whose owner was collected without calling close(). */
    private static final class Cleanup extends PhantomReference<NativeHandle> {
        private static final ReferenceQueue<NativeHandle> QUEUE = new ReferenceQueue<>();
        private static final Set<Cleanup> LIVE = new HashSet<>();

        private final State state;

        Cleanup(NativeHandle owner, State state) {
            super(owner, QUEUE);
            this.state = state;
            synchronized (LIVE) {
                if (LIVE.isEmpty()) {
                    Thread reaper = new Thread(Cleanup::reap, "lean-pq native handle cleanup");
                    reaper.setDaemon(true);
                    reaper.setContextClassLoader(null);
                    reaper.start();
                }
                LIVE.add(this);
            }
        }

        private static void reap() {
            while (true) {
                Cleanup cleanup;
                try {
                    cleanup = (Cleanup) QUEUE.remove();
                } catch (InterruptedException ignored) {
                    continue;
                }
                try {
                    cleanup.state.run();
                } catch (RuntimeException | LinkageError error) {
                    Logger.getLogger(NativeHandle.class.getName())
                        .log(Level.WARNING, "could not release a lean-pq native handle", error);
                } finally {
                    cleanup.clear();
                }
                synchronized (LIVE) {
                    LIVE.remove(cleanup);
                    if (LIVE.isEmpty()) {
                        return;
                    }
                }
            }
        }
    }

    private static final class State implements Runnable {
        private final Consumer<Pointer> destroyer;
        private Pointer pointer;
        private int borrows;
        private boolean closeRequested;

        private State(Pointer pointer, Consumer<Pointer> destroyer) {
            this.pointer = Objects.requireNonNull(pointer, "pointer");
            this.destroyer = Objects.requireNonNull(destroyer, "destroyer");
        }

        synchronized Borrow borrow() {
            if (closeRequested) {
                throw new IllegalStateException("native object is closed");
            }
            borrows++;
            return new Borrow(this, pointer);
        }

        synchronized void release() {
            borrows--;
            if (closeRequested && borrows == 0) {
                destroy();
            }
        }

        @Override
        public synchronized void run() {
            closeRequested = true;
            if (borrows == 0) {
                destroy();
            }
        }

        private void destroy() {
            if (pointer != null) {
                Pointer owned = pointer;
                pointer = null;
                destroyer.accept(owned);
            }
        }
    }
}
