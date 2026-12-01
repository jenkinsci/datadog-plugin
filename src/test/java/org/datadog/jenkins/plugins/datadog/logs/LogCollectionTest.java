package org.datadog.jenkins.plugins.datadog.logs;

import hudson.ExtensionList;
import hudson.model.Computer;
import hudson.model.FreeStyleProject;
import hudson.model.labels.LabelAtom;
import hudson.slaves.DumbSlave;
import hudson.tasks.BatchFile;
import hudson.tasks.Shell;

import java.util.List;
import jenkins.model.Jenkins.MasterComputer;
import net.sf.json.JSONObject;
import org.datadog.jenkins.plugins.datadog.DatadogGlobalConfiguration;
import org.datadog.jenkins.plugins.datadog.DatadogUtilities;
import org.datadog.jenkins.plugins.datadog.clients.ClientHolder;
import org.datadog.jenkins.plugins.datadog.clients.DatadogClientStub;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.steps.durable_task.DurableTaskStep;
import org.junit.Assert;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class LogCollectionTest {

    @ClassRule
    public static JenkinsRule j = new JenkinsRule();
    private static DatadogClientStub stubClient = new DatadogClientStub();
    private static DumbSlave worker;

    @BeforeClass
    public static void staticSetup() throws Exception {
        ClientHolder.setClient(stubClient);
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        ExtensionList.clearLegacyInstances();
        cfg.setCollectBuildLogs(true);
        worker = j.createOnlineSlave(new LabelAtom("test"));
    }

    @Before
    public void setup() {
        stubClient.getLogLines().clear();
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setCollectBuildLogs(true);
        cfg.setEnableCiVisibility(false);
    }


    @Test
    public void testFreeStyleProject() throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        MasterComputer master = null;
        for(Computer c: j.jenkins.getComputers()){
            if(c instanceof MasterComputer){
                master = (MasterComputer)c;
                break;
            }
        }
        if(master == null){
            Assert.fail("Unable to find the master computer.");
        }

        if(master.isUnix()){
            p.getBuildersList().add(new Shell("echo foo"));
        } else {
            p.getBuildersList().add(new BatchFile("echo foo"));
        }
        p.scheduleBuild2(0).get();
        assertLogs("foo", false);
    }

    @Test
    public void testFreeStyleProjectWithTraces() throws Exception {
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setEnableCiVisibility(true);

        FreeStyleProject p = j.createFreeStyleProject();
        MasterComputer master = null;
        for(Computer c: j.jenkins.getComputers()){
            if(c instanceof MasterComputer){
                master = (MasterComputer)c;
                break;
            }
        }
        if(master == null){
            Assert.fail("Unable to find the master computer.");
        }

        if(master.isUnix()){
            p.getBuildersList().add(new Shell("echo foo"));
        } else {
            p.getBuildersList().add(new BatchFile("echo foo"));
        }
        p.scheduleBuild2(0).get();
        assertLogs("foo", true);
    }

    @Test
    public void testPipeline() throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "pipeline");
        p.setDefinition(new CpsFlowDefinition("echo 'foo'\n", true));
        p.scheduleBuild2(0).get();
        assertLogs("foo", false);
    }

    @Test
    public void testPipelineWithTraces() throws Exception {
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setEnableCiVisibility(true);

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "pipeline-traces");
        p.setDefinition(new CpsFlowDefinition("echo 'foo'\n", true));
        p.scheduleBuild2(0).get();
        assertLogs("foo", true);
    }

    @Test
    public void testPipelineOnWorkerNode() throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "pipelineOnWorkerNode");
        p.setDefinition(new CpsFlowDefinition("node('test') {echo 'foo'}\n", true));
        p.scheduleBuild2(0).get();
        assertLogs("foo", false);
    }

    @Test
    public void testPipelineOnWorkerNodeWithTraces() throws Exception {
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setEnableCiVisibility(true);

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "pipelineOnWorkerNode-traces");
        p.setDefinition(new CpsFlowDefinition("node('test') {echo 'foo'}\n", true));
        p.scheduleBuild2(0).get();
        assertLogs("foo", true);
    }

    @Test
    public void testPipelineDurableTaskOnWorkerNodeWithUseWatching() throws Exception {
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setEnableCiVisibility(true);

        boolean previousUseWatching = DurableTaskStep.USE_WATCHING;
        DurableTaskStep.USE_WATCHING = true;
        try {
            Computer workerComputer = worker.toComputer();
            Assert.assertNotNull("Expected worker computer to be online", workerComputer);
            String step = Boolean.TRUE.equals(workerComputer.isUnix())
                    ? "sh 'echo durable-task-watching-stdout; echo durable-task-watching-stderr >&2'"
                    : "bat 'echo durable-task-watching-stdout & echo durable-task-watching-stderr 1>&2'";

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "pipelineDurableTaskWatching");
            p.setDefinition(new CpsFlowDefinition("node('test') {\n  echo 'controller-echo-marker'\n  " + step + "\n}\n", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));

            assertLogs("controller-echo-marker", true);
            assertLogs("durable-task-watching-stdout", true);
            assertLogs("durable-task-watching-stderr", true);
        } finally {
            DurableTaskStep.USE_WATCHING = previousUseWatching;
        }
    }

    @Test
    public void testPipelineDatadogStepDurableTaskOnWorkerNodeWithUseWatching() throws Exception {
        DatadogGlobalConfiguration cfg = DatadogUtilities.getDatadogGlobalDescriptor();
        cfg.setCollectBuildLogs(false);
        cfg.setEnableCiVisibility(true);

        boolean previousUseWatching = DurableTaskStep.USE_WATCHING;
        DurableTaskStep.USE_WATCHING = true;
        try {
            Computer workerComputer = worker.toComputer();
            Assert.assertNotNull("Expected worker computer to be online", workerComputer);
            String step = Boolean.TRUE.equals(workerComputer.isUnix())
                    ? "sh 'echo datadog-step-watching-stdout'"
                    : "bat 'echo datadog-step-watching-stdout'";

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "pipelineDatadogStepWatching");
            p.setDefinition(new CpsFlowDefinition("datadog(collectLogs: true) {\n  node('test') {\n    " + step + "\n  }\n}\n", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));

            assertLogs("datadog-step-watching-stdout", true);
        } finally {
            DurableTaskStep.USE_WATCHING = previousUseWatching;
        }
    }

    private void assertLogs(final String expectedMessage, final boolean checkTraces) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (containsLog(expectedMessage, checkTraces)) {
                return;
            }
            Thread.sleep(100L);
        }
        Assert.fail("loglines does not contain '" + expectedMessage + "' message. Got: " + stubClient.getLogLines());
    }

    private boolean containsLog(final String expectedMessage, final boolean checkTraces) {
        boolean hasExpectedMessage = false;
        List<JSONObject> logLines = stubClient.getLogLines();
        for (final JSONObject logLine : logLines) {
            if (checkTraces) {
                Assert.assertNotNull(logLine.get("dd.trace_id"));
                Assert.assertNotNull(logLine.get("dd.span_id"));
            }
            if (!hasExpectedMessage) {
                hasExpectedMessage = expectedMessage.equals(logLine.get("message"));
            }
        }
        return hasExpectedMessage;
    }

}
