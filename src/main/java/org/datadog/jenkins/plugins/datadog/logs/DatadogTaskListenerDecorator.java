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
import hudson.remoting.Channel;
import hudson.remoting.RemoteOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import jenkins.util.JenkinsJVM;
import org.datadog.jenkins.plugins.datadog.DatadogUtilities;
import org.datadog.jenkins.plugins.datadog.model.BuildData;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.log.TaskListenerDecorator;

public class DatadogTaskListenerDecorator extends TaskListenerDecorator {
    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = Logger.getLogger(DatadogTaskListenerDecorator.class.getName());

    private final BuildData buildData;

    public DatadogTaskListenerDecorator(WorkflowRun run) {
        this.buildData = BuildData.create(run, null);
    }

    @Nonnull
    @Override
    public OutputStream decorate(@Nonnull OutputStream outputStream) {
        DatadogWriter writer = new DatadogWriter(this.buildData);
        return new DatadogOutputStream(outputStream, writer);
    }

    private Object writeReplace() {
        // When serialized over Remoting to an agent (e.g. DurableTaskStep.USE_WATCHING=true),
        // LogWriterFactory.LOG_WRITER only exists on the controller. Export a controller-side
        // DatadogOutputStream via RemoteOutputStream so agent output is shipped from the controller.
        if (Channel.current() != null && JenkinsJVM.isJenkinsJVM()) {
            OutputStream controllerSink = new DatadogOutputStream(
                    OutputStream.nullOutputStream(), new DatadogWriter(this.buildData));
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
            return new BestEffortTeeOutputStream(outputStream, remoteSink);
        }
    }

    private static final class BestEffortTeeOutputStream extends FilterOutputStream {
        private final OutputStream sideSink;
        private boolean sinkFailed;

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
