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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import hudson.EnvVars;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.datadog.jenkins.plugins.datadog.DatadogGlobalConfiguration;
import org.datadog.jenkins.plugins.datadog.DatadogUtilities;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.log.TaskListenerDecorator;
import org.jetbrains.annotations.NotNull;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class DatadogTaskListenerDecoratorTest {
    @ClassRule
    public static JenkinsRule JENKINS = new JenkinsRule();

    private WorkflowRun workflowRun;   
    private WorkflowJob job; 

    @Before
    public void setupMock() throws Exception {
        workflowRun = mock(WorkflowRun.class);
        job = mock(WorkflowJob.class);

        when(job.getFullName()).thenReturn("Pipeline job");
        when(workflowRun.getParent()).thenReturn(job);
        when(workflowRun.getEnvironment(any())).thenReturn(mock(EnvVars.class));
        when(workflowRun.getCharset()).thenReturn(mock(Charset.class));
    }

    @Test
    public void testSerializeDeserialize() throws Exception {
        DatadogTaskListenerDecorator datadogTaskListenerDecorator = new DatadogTaskListenerDecorator(workflowRun);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ObjectOutputStream out = new ObjectOutputStream(bos);

        datadogTaskListenerDecorator.decorate(System.out);

        // Serialize
        out.writeObject(datadogTaskListenerDecorator);
        out.flush();
        byte[] bytes = bos.toByteArray();
        out.close(); 
        bos.close();

        ByteArrayInputStream bis = new ByteArrayInputStream(bytes);
        ObjectInputStream in = new ObjectInputStream(bis);

        // Deserialize
        DatadogTaskListenerDecorator datadogTaskListenerDecoratorDes = (DatadogTaskListenerDecorator) in.readObject();
        in.close();
        bis.close();

        // Assert decorate can be called
        datadogTaskListenerDecoratorDes.decorate(System.out);
    }

    @Test
    public void testExcludedJobsAreNotDecorated() throws Exception {
        String jobName = "my-job";

        givenJobIsExcludedFromTracking(jobName);
        WorkflowRun run = givenBuildNamed(jobName);

        FlowExecutionOwner executionOwner = mock(FlowExecutionOwner.class);
        when(executionOwner.getExecutable()).thenReturn(run);
        DatadogTaskListenerDecorator.Factory factory = new DatadogTaskListenerDecorator.Factory();
        TaskListenerDecorator taskListenerDecorator = factory.of(executionOwner);

        assertNull(taskListenerDecorator);
    }

    @Test
    public void testDelayedSendBatchesSingleByteWrites() throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        AtomicInteger writeCalls = new AtomicInteger();
        OutputStream countingSink = new OutputStream() {
            @Override
            public void write(int b) {
                writeCalls.incrementAndGet();
                received.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                writeCalls.incrementAndGet();
                received.write(b, off, len);
            }
        };

        try (DatadogTaskListenerDecorator.DelayedSendOutputStream out =
                new DatadogTaskListenerDecorator.DelayedSendOutputStream(countingSink, 32, 60_000)) {
            for (int i = 0; i < 100; i++) {
                out.write('a');
            }
            // 100 bytes with 32-byte buffer: 3 full-buffer sends (96 bytes), 4 bytes still buffered
            assertEquals(3, writeCalls.get());
            assertEquals(96, received.size());
            out.flush();
            assertEquals(4, writeCalls.get());
            assertEquals(100, received.size());
        }
    }

    @Test
    public void testDelayedSendFlushesOnTimer() throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        AtomicInteger writeCalls = new AtomicInteger();
        CountDownLatch sent = new CountDownLatch(1);
        OutputStream countingSink = new OutputStream() {
            @Override
            public void write(int b) {
                writeCalls.incrementAndGet();
                received.write(b);
                sent.countDown();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                writeCalls.incrementAndGet();
                received.write(b, off, len);
                sent.countDown();
            }
        };

        try (DatadogTaskListenerDecorator.DelayedSendOutputStream out =
                new DatadogTaskListenerDecorator.DelayedSendOutputStream(countingSink, 32, 50)) {
            // 4 bytes never fill the 32-byte buffer, so only the timer can send them
            out.write("abcd".getBytes(StandardCharsets.UTF_8));
            assertTrue("Expected timer to flush buffered bytes", sent.await(5, TimeUnit.SECONDS));
            assertEquals(1, writeCalls.get());
            assertEquals("abcd", received.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void testDelayedSendStopsSendingAfterIoException() throws Exception {
        AtomicInteger writeCalls = new AtomicInteger();
        OutputStream failingSink = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                writeCalls.incrementAndGet();
                throw new IOException("broken channel");
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                writeCalls.incrementAndGet();
                throw new IOException("broken channel");
            }
        };

        try (DatadogTaskListenerDecorator.DelayedSendOutputStream out =
                new DatadogTaskListenerDecorator.DelayedSendOutputStream(failingSink, 4, 60_000)) {
            out.write("1234".getBytes(StandardCharsets.UTF_8));
            try {
                out.flush();
            } catch (IOException expected) {
                // expected once
            }
            assertEquals(1, writeCalls.get());
            // Subsequent writes and flushes are no-ops once failed
            out.write("567890".getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertEquals(1, writeCalls.get());
        }
    }

    @Test
    public void testControllerSinkClosesAndDropsDelegateOnCloseAll() throws Exception {
        ByteArrayOutputStream delegateData = new ByteArrayOutputStream();
        AtomicBoolean closed = new AtomicBoolean();
        OutputStream delegate = new OutputStream() {
            @Override
            public void write(int b) {
                delegateData.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                delegateData.write(b, off, len);
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        String runId = "test-job#42";
        DatadogTaskListenerDecorator.ControllerSink sink = DatadogTaskListenerDecorator.ControllerSink.open(runId, delegate);
        sink.write("before-close".getBytes(StandardCharsets.UTF_8));
        DatadogTaskListenerDecorator.ControllerSink.closeAll(runId);

        assertTrue(closed.get());
        // Writes after closeAll are ignored because delegate was dropped
        sink.write("after-close".getBytes(StandardCharsets.UTF_8));
        assertEquals("before-close", delegateData.toString(StandardCharsets.UTF_8));
    }

    private static void givenJobIsExcludedFromTracking(String jobName) {
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setExcluded(jobName);
    }

    private static @NotNull WorkflowRun givenBuildNamed(String jobName) {
        WorkflowJob job = mock(WorkflowJob.class);
        when(job.getFullName()).thenReturn(jobName);

        WorkflowRun run = mock(WorkflowRun.class);
        when(run.getParent()).thenReturn(job);
        return run;
    }
}
