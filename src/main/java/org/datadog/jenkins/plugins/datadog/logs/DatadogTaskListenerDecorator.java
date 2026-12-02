/*
The MIT License

Copyright (c) 2015-Present Datadog, Inc <opensource@datadoghq.com>
All rights reserved.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
 */
package org.datadog.jenkins.plugins.datadog.logs;

import hudson.Extension;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.listeners.RunListener;
import hudson.remoting.Channel;
import hudson.remoting.RemoteOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import jenkins.util.JenkinsJVM;
import jenkins.util.Timer;
import org.datadog.jenkins.plugins.datadog.DatadogUtilities;
import org.datadog.jenkins.plugins.datadog.model.BuildData;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.log.TaskListenerDecorator;

public class DatadogTaskListenerDecorator extends TaskListenerDecorator {
    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = Logger.getLogger(DatadogTaskListenerDecorator.class.getName());

    private final BuildData buildData;
    // null for decorators saved by older plugin versions (for example in program.dat)
    @Nullable
    private final String runId;

    public DatadogTaskListenerDecorator(WorkflowRun run) {
        this.buildData = BuildData.create(run, null);
        this.runId = run != null ? run.getExternalizableId() : null;
    }

    @Nonnull
    @Override
    public OutputStream decorate(@Nonnull OutputStream outputStream) {
        DatadogWriter writer = new DatadogWriter(this.buildData);
        return new DatadogOutputStream(outputStream, writer);
    }

    private Object writeReplace() {
        // When serialized over Remoting to an agent (e.g. DurableTaskStep.USE_WATCHING=true,
        // or git-client callables), LogWriterFactory.LOG_WRITER only exists on the controller.
        // Export a controller-side DatadogOutputStream via RemoteOutputStream so agent output
        // is shipped from the controller.
        if (Channel.current() != null && JenkinsJVM.isJenkinsJVM()) {
            OutputStream controllerSink = ControllerSink.open(runId, new DatadogOutputStream(
                    OutputStream.nullOutputStream(), new DatadogWriter(this.buildData)));
            return new RemoteDecorator(new RemoteOutputStream(controllerSink));
        }
        return this;
    }

    private static final class RemoteDecorator extends TaskListenerDecorator {
        private static final long serialVersionUID = 1L;
        private final RemoteOutputStream remoteSink;

        private RemoteDecorator(RemoteOutputStream remoteSink) {
            this.remoteSink = remoteSink;
        }

        @Nonnull
        @Override
        public OutputStream decorate(@Nonnull OutputStream outputStream) {
            return new BestEffortTeeOutputStream(outputStream, new DelayedSendOutputStream(remoteSink));
        }
    }

    /**
     * Runs on the agent. Buffers output and sends it to the controller when 64 KiB pile up, or at most
     * one second after the first unsent byte, like Jenkins' own DelayBufferedOutputStream. The timer is
     * only scheduled while there is unsent data, so it never keeps an idle stream alive.
     */
    static final class DelayedSendOutputStream extends OutputStream {
        private static final int BUFFER_SIZE = 64 * 1024;
        private static final long MAX_DELAY_MS = 1_000;

        private final OutputStream out;
        private final byte[] buf;
        private final long maxDelayMs;
        private int count;
        private boolean sendScheduled;
        private boolean failed;

        DelayedSendOutputStream(OutputStream out) {
            this(out, BUFFER_SIZE, MAX_DELAY_MS);
        }

        DelayedSendOutputStream(OutputStream out, int bufferSize, long maxDelayMs) {
            this.out = out;
            this.buf = new byte[bufferSize];
            this.maxDelayMs = maxDelayMs;
        }

        @Override
        public synchronized void write(int b) throws IOException {
            if (failed) {
                return;
            }
            if (count == buf.length) {
                send();
            }
            buf[count++] = (byte) b;
            scheduleSend();
        }

        @Override
        public synchronized void write(@Nonnull byte[] b, int off, int len) throws IOException {
            if (failed) {
                return;
            }
            while (len > 0) {
                if (count == buf.length) {
                    send();
                }
                int n = Math.min(len, buf.length - count);
                System.arraycopy(b, off, buf, count, n);
                count += n;
                off += n;
                len -= n;
            }
            scheduleSend();
        }

        @Override
        public synchronized void flush() throws IOException {
            if (!failed) {
                send(); // RemoteOutputStream doesn't buffer, so there is nothing else to flush
            }
        }

        @Override
        public synchronized void close() throws IOException {
            try {
                if (!failed) {
                    send();
                }
            } finally {
                out.close();
            }
        }

        private void send() throws IOException {
            if (count > 0) {
                int n = count;
                count = 0;
                try {
                    out.write(buf, 0, n);
                } catch (IOException e) {
                    failed = true;
                    throw e;
                }
            }
        }

        private void scheduleSend() {
            if (!sendScheduled && !failed && count > 0) {
                sendScheduled = true;
                Timer.get().schedule(this::timedSend, maxDelayMs, TimeUnit.MILLISECONDS);
            }
        }

        private synchronized void timedSend() {
            sendScheduled = false;
            if (failed) {
                return;
            }
            try {
                send();
            } catch (IOException e) {
                LOGGER.log(Level.FINE, "Failed to send build log output to controller", e);
            }
        }
    }

    /**
     * Controller end of the stream sent to the agent. Holds the DatadogOutputStream (and its
     * BuildData) only until the agent closes the stream or shortly after the build is finalized.
     */
    static final class ControllerSink extends OutputStream {
        // Weak, so sinks the agent already released can be collected before the build ends.
        private static final Map<String, Set<ControllerSink>> OPEN = new ConcurrentHashMap<>();

        private OutputStream delegate;

        private ControllerSink(OutputStream delegate) {
            this.delegate = delegate;
        }

        static ControllerSink open(@Nullable String runId, OutputStream delegate) {
            ControllerSink sink = new ControllerSink(delegate);
            if (runId != null) {
                OPEN.computeIfAbsent(runId, id -> Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>())))
                        .add(sink);
            }
            return sink;
        }

        static void closeAll(String runId) {
            Set<ControllerSink> sinks = OPEN.remove(runId);
            if (sinks == null) {
                return;
            }
            List<ControllerSink> snapshot;
            synchronized (sinks) {
                snapshot = new ArrayList<>(sinks);
            }
            for (ControllerSink sink : snapshot) {
                try {
                    sink.close();
                } catch (IOException e) {
                    LOGGER.log(Level.FINE, "Failed to close build log sink for " + runId, e);
                }
            }
        }

        @Override
        public synchronized void write(int b) throws IOException {
            if (delegate != null) {
                delegate.write(b);
            }
        }

        @Override
        public synchronized void write(@Nonnull byte[] b, int off, int len) throws IOException {
            if (delegate != null) {
                delegate.write(b, off, len);
            }
        }

        @Override
        public synchronized void flush() throws IOException {
            if (delegate != null) {
                delegate.flush();
            }
        }

        @Override
        public synchronized void close() throws IOException {
            if (delegate != null) {
                try {
                    delegate.close(); // sends a trailing partial line, if any
                } finally {
                    delegate = null;
                }
            }
        }
    }

    @Extension
    public static final class CloseRemoteSinks extends RunListener<Run<?, ?>> {
        @Override
        public void onFinalized(Run<?, ?> run) {
            String runId = run.getExternalizableId();
            // Leave time for output the agent may still be buffering.
            Timer.get().schedule(() -> ControllerSink.closeAll(runId), 10, TimeUnit.SECONDS);
        }
    }

    private static final class BestEffortTeeOutputStream extends FilterOutputStream {
        private final OutputStream sideSink;
        private volatile boolean sinkFailed;

        private BestEffortTeeOutputStream(OutputStream primary, OutputStream sideSink) {
            super(primary);
            this.sideSink = sideSink;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            if (!sinkFailed) {
                try {
                    sideSink.write(b);
                } catch (IOException e) {
                    sinkFailed = true;
                    LOGGER.log(Level.FINE, "Failed to forward build log byte to controller", e);
                }
            }
        }

        @Override
        public void write(@Nonnull byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            if (!sinkFailed) {
                try {
                    sideSink.write(b, off, len);
                } catch (IOException e) {
                    sinkFailed = true;
                    LOGGER.log(Level.FINE, "Failed to forward build log chunk to controller", e);
                }
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
            if (!sinkFailed) {
                try {
                    sideSink.flush();
                } catch (IOException e) {
                    sinkFailed = true;
                    LOGGER.log(Level.FINE, "Failed to flush build log sink to controller", e);
                }
            }
        }

        @Override
        public void close() throws IOException {
            try {
                out.close();
            } finally {
                try {
                    sideSink.close();
                } catch (IOException e) {
                    sinkFailed = true;
                    LOGGER.log(Level.FINE, "Failed to close build log sink to controller", e);
                }
            }
        }
    }

    @Extension
    public static final class Factory implements TaskListenerDecorator.Factory {

        @Override
        /*
          Data stream is passed to this decorator first (it actually sees data in the last)
         */
        public boolean isAppliedBeforeMainDecorator() {
            return true;
        }

        @Override
        @Nullable
        public TaskListenerDecorator of(@Nonnull FlowExecutionOwner owner) {
            if (!DatadogUtilities.getDatadogGlobalDescriptor().isCollectBuildLogs()) {
                return null;
            }
            try {
                Queue.Executable executable = owner.getExecutable();
                if (executable instanceof WorkflowRun) {
                    WorkflowRun run = (WorkflowRun) executable;
                    if (DatadogUtilities.isJobTracked(run)) {
                        return new DatadogTaskListenerDecorator(run);
                    }
                }
            } catch (IOException ex) {
                LOGGER.log(Level.WARNING, null, ex);
            }
            return null;
        }
    }
}
