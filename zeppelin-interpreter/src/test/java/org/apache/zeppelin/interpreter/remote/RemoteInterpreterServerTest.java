/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.zeppelin.interpreter.remote;

import org.apache.thrift.TException;
import org.apache.thrift.server.TServer;
import org.apache.thrift.server.TSimpleServer;
import org.apache.thrift.transport.TServerSocket;
import org.apache.zeppelin.interpreter.Constants;
import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterException;
import org.apache.zeppelin.interpreter.InterpreterResult;
import org.apache.zeppelin.interpreter.LazyOpenInterpreter;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterServer.InterpretJob;
import org.apache.zeppelin.interpreter.thrift.ExecutionIdentity;
import org.apache.zeppelin.interpreter.thrift.ProcessIdentity;
import org.apache.zeppelin.interpreter.thrift.RecoveredExecution;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterContext;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterEventService;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResult;
import org.apache.zeppelin.scheduler.Job;
import org.apache.zeppelin.scheduler.Job.Status;
import org.apache.zeppelin.scheduler.Scheduler;
import org.apache.zeppelin.scheduler.SchedulerFactory;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class RemoteInterpreterServerTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterServerTest.class);

  @Test
  void testStartStop() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId", true);

    startRemoteInterpreterServer(server, 10 * 1000);
    stopRemoteInterpreterServer(server, 10 * 10000);
  }

  @Test
  void existingContextUsesNewRegistrationWithoutChangingExecutionOnReconnect() throws Exception {
    RemoteInterpreterEventService.Iface receiver = mock(RemoteInterpreterEventService.Iface.class);
    try (TServerSocket socket = new TServerSocket(0)) {
      TServer events = new TSimpleServer(new TServer.Args(socket)
          .processor(new RemoteInterpreterEventService.Processor<>(receiver)));
      Thread listener = new Thread(events::serve);
      listener.start();
      int port = socket.getServerSocket().getLocalPort();
      try (RemoteInterpreterEventClient client = new RemoteInterpreterEventClient("localhost", port, 1)) {
        RemoteInterpreterServer server = new RemoteInterpreterServer(null, 0, ":", "initial", true);
        server.intpEventClient = client;
        server.init(Map.of(Constants.LOGICAL_GROUP_ID, "group",
            Constants.PROCESS_REGISTRATION_ID, "registration-1"));
        InterpreterContext context = InterpreterContext.builder()
            .setNoteId("note").setParagraphId("paragraph").setExecutionId("execution")
            .setIntpEventClient(client).build();
        ExecutionIdentity execution = new ExecutionIdentity("note", "paragraph", "execution");
        context.getIntpEventClient().checkpointOutput(context.getExecutionIdentity());
        verify(receiver).checkpointOutput(new ProcessIdentity("group", "registration-1"), execution);

        assertTrue(server.getRetainedExecutions().isEmpty());
        server.reconnect("localhost", port, "registration-2");
        context.getIntpEventClient().checkpointOutput(context.getExecutionIdentity());
        verify(receiver).checkpointOutput(new ProcessIdentity("group", "registration-2"), execution);
      } finally {
        events.stop();
        listener.join(5000);
      }
    }
  }

  private void startRemoteInterpreterServer(RemoteInterpreterServer server, int timeout)
          throws InterruptedException, TException {
    assertEquals(false, server.isRunning());
    server.start();
    long startTime = System.currentTimeMillis();
    while (System.currentTimeMillis() - startTime < timeout) {
      if (server.isRunning()) {
        break;
      }
      Thread.sleep(200);
    }
    assertEquals(true, server.isRunning());
    assertEquals(true, RemoteInterpreterUtils.checkIfRemoteEndpointAccessible("localhost",
        server.getPort()));

    server.init(new HashMap<>());
    assertNotNull(server.getProperties());
    assertNotNull(server.getLifecycleManager());
  }

  private void stopRemoteInterpreterServer(RemoteInterpreterServer server, int timeout)
      throws TException, InterruptedException {
    assertEquals(true, server.isRunning());
    server.shutdown();
    long startTime = System.currentTimeMillis();
    while (System.currentTimeMillis() - startTime < timeout) {
      if (!server.isRunning()) {
        break;
      }
      Thread.sleep(200);
    }
    assertEquals(false, server.isRunning());
    assertEquals(false, RemoteInterpreterUtils.checkIfRemoteEndpointAccessible("localhost",
        server.getPort()));
  }

  @Test
  void cancelledPendingJobDoesNotRunWhenFifoWorkerReachesIt() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer(null, 0, ":", "group", true);
    server.init(Map.of());
    server.intpEventClient = mock(RemoteInterpreterEventClient.class);
    String className = Test1Interpreter.class.getName();
    server.createInterpreter("group", "session", className, Map.of(), "alice");
    Test1Interpreter interpreter = (Test1Interpreter) ((LazyOpenInterpreter)
        server.getInterpreter("session", className)).getInnerInterpreter();
    Scheduler scheduler = interpreter.getScheduler();
    RemoteInterpreterContext context = new RemoteInterpreterContext()
        .setNoteId("note").setParagraphId("pending").setExecutionId("current")
        .setAuthenticationInfo(new AuthenticationInfo("alice").toJson())
        .setGui("{}").setNoteGui("{}").setLocalProperties(new HashMap<>());
    FutureTask<RemoteInterpreterResult> pending = new FutureTask<>(() ->
        server.interpret("session", className, "SINGLE_OUTPUT_SUCCESS", context));
    CountDownLatch drained = new CountDownLatch(1);
    InterpretJob gate = new InterpretJob("gate", "gate", null, interpreter, "", null) {
      @Override
      public InterpreterResult jobRun() {
        return new InterpreterResult(InterpreterResult.Code.SUCCESS);
      }
    };
    try {
      Job<?> queued;
      // Hold an earlier FIFO job so the real interpret RPC cannot leave PENDING.
      synchronized (gate) {
        scheduler.submit(gate);
        new Thread(pending).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (scheduler.getJob("pending") == null && System.nanoTime() < deadline) {
          Thread.sleep(10);
        }
        queued = scheduler.getJob("pending");
        assertNotNull(queued);
        server.cancel("session", className, context.deepCopy().setExecutionId("stale"));
        server.cancel("other", className, context);
        server.cancel("session", className, context.deepCopy().setNoteId("clone"));
        server.cancel("session", className, context.deepCopy()
            .setAuthenticationInfo(new AuthenticationInfo("bob").toJson()));
        assertEquals(Status.PENDING, queued.getStatus());
        server.cancel("session", className, context);
        assertEquals("KEEP_PREVIOUS_RESULT", pending.get(5, TimeUnit.SECONDS).code);
        assertEquals(Status.ABORT, queued.getStatus());
        assertTrue(server.getRetainedExecutions().isEmpty());
      }
      scheduler.submit(new InterpretJob("next", "next", null, interpreter, "", null) {
        @Override
        public InterpreterResult jobRun() {
          drained.countDown();
          return new InterpreterResult(InterpreterResult.Code.SUCCESS);
        }
      });
      assertTrue(drained.await(5, TimeUnit.SECONDS));
      assertNull(queued.getDateStarted());
      assertEquals(Status.ABORT, queued.getStatus());
      assertFalse(interpreter.cancelled.get());
    } finally {
      SchedulerFactory.singleton().removeScheduler(scheduler.getName());
    }
  }

  @Test
  void testInterpreter() throws Exception {
    final RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId", true);
    server.init(new HashMap<>());
    server.intpEventClient = mock(RemoteInterpreterEventClient.class);

    Map<String, String> intpProperties = new HashMap<>();
    intpProperties.put("property_1", "value_1");
    intpProperties.put("zeppelin.interpreter.result.cache", "60");
    intpProperties.put("zeppelin.interpreter.localRepo", "/tmp");

    // create Test1Interpreter in session_1
    server.createInterpreter("group_1", "session_1", Test1Interpreter.class.getName(),
        intpProperties, "user_1");
    Test1Interpreter interpreter1 = (Test1Interpreter)
        ((LazyOpenInterpreter) server.getInterpreterGroup().get("session_1").get(0))
            .getInnerInterpreter();
    assertEquals(1, server.getInterpreterGroup().getSessionNum());
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());
    assertEquals("value_1", interpreter1.getProperty("property_1"));

    // create duplicated Test1Interpreter in session_1
    server.createInterpreter("group_1", "session_1", Test1Interpreter.class.getName(),
            intpProperties, "user_1");
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());

    // create Test2Interpreter in session_1
    server.createInterpreter("group_1", "session_1", Test2Interpreter.class.getName(),
        intpProperties, "user_1");
    assertEquals(2, server.getInterpreterGroup().get("session_1").size());

    // create Test1Interpreter in session_2
    server.createInterpreter("group_1", "session_2", Test1Interpreter.class.getName(),
        intpProperties, "user_1");
    assertEquals(2, server.getInterpreterGroup().getSessionNum());
    assertEquals(2, server.getInterpreterGroup().get("session_1").size());
    assertEquals(1, server.getInterpreterGroup().get("session_2").size());

    final RemoteInterpreterContext intpContext = new RemoteInterpreterContext();
    intpContext.setNoteId("note_1");
    intpContext.setParagraphId("paragraph_1");
    intpContext.setExecutionId("execution_1");
    intpContext.setAuthenticationInfo(new AuthenticationInfo("alice").toJson());
    intpContext.setPersonalized(true);
    intpContext.setGui("{}");
    intpContext.setNoteGui("{}");
    intpContext.setLocalProperties(new HashMap<>());

    // single output of SUCCESS
    RemoteInterpreterResult result = server.interpret("session_1", Test1Interpreter.class.getName(),
        "SINGLE_OUTPUT_SUCCESS", intpContext);
    assertEquals("SUCCESS", result.code);
    assertEquals(1, result.getMsg().size());
    assertEquals("SINGLE_OUTPUT_SUCCESS", result.getMsg().get(0).getData());

    // A cloned paragraph with the same ID must not displace the original cached execution.
    RemoteInterpreterContext clone = intpContext.deepCopy()
        .setNoteId("note_2").setExecutionId("clone-execution");
    server.interpret("session_1", Test1Interpreter.class.getName(), "SINGLE_OUTPUT_ERROR", clone);
    RemoteInterpreterContext recovery = intpContext.deepCopy();
    recovery.putToLocalProperties("isRecover", "true");
    RemoteInterpreterResult recovered = server.interpret(
        "session_1", Test1Interpreter.class.getName(), "", recovery);
    assertEquals("SUCCESS", recovered.code);
    assertEquals("SINGLE_OUTPUT_SUCCESS", recovered.getMsg().get(0).getData());
    assertEquals("ERROR", server.interpret("session_2", Test1Interpreter.class.getName(),
        "", recovery).code);
    assertEquals("ERROR", server.interpret("session_1", Test1Interpreter.class.getName(),
        "", recovery.deepCopy().setAuthenticationInfo(new AuthenticationInfo("bob").toJson())).code);
    assertEquals("ERROR", server.interpret("session_1", Test1Interpreter.class.getName(),
        "", recovery.deepCopy().setPersonalized(false)).code);
    RemoteInterpreterContext otherUser = intpContext.deepCopy().setExecutionId("bob-execution")
        .setAuthenticationInfo(new AuthenticationInfo("bob").toJson());
    server.interpret("session_1", Test1Interpreter.class.getName(), "SINGLE_OUTPUT_SUCCESS", otherUser);

    intpContext.setExecutionId("execution_2");
    // combo output of SUCCESS
    result = server.interpret("session_1", Test1Interpreter.class.getName(), "COMBO_OUTPUT_SUCCESS",
        intpContext);
    assertEquals("SUCCESS", result.code);
    assertEquals(2, result.getMsg().size());
    assertEquals("INTERPRETER_OUT", result.getMsg().get(0).getData());
    assertEquals("SINGLE_OUTPUT_SUCCESS", result.getMsg().get(1).getData());

    // single output of ERROR
    intpContext.setExecutionId("execution_3");
    result = server.interpret("session_1", Test1Interpreter.class.getName(), "SINGLE_OUTPUT_ERROR",
        intpContext);
    assertEquals("ERROR", result.code);
    assertEquals(1, result.getMsg().size());
    assertEquals("SINGLE_OUTPUT_ERROR", result.getMsg().get(0).getData());

    // getFormType
    String formType = server.getFormType("session_1", Test1Interpreter.class.getName());
    assertEquals("NATIVE", formType);

    // cancel
    intpContext.setExecutionId("execution_4");
    Thread sleepThread = new Thread() {
      @Override
      public void run() {
        try {
          server.interpret("session_1", Test1Interpreter.class.getName(), "SLEEP", intpContext);
        } catch (TException e) {
          e.printStackTrace();
        }
      }
    };
    sleepThread.start();

    String className = Test1Interpreter.class.getName();
    List<RecoveredExecution> retained = List.of(
        new RecoveredExecution("note_2", "paragraph_1", "clone-execution",
            "session_1", className, "alice", true),
        new RecoveredExecution("note_1", "paragraph_1", "bob-execution",
            "session_1", className, "bob", true),
        new RecoveredExecution("note_1", "paragraph_1", "execution_4",
            "session_1", className, "alice", true));
    try {
      assertTrue(interpreter1.sleepStarted.await(5, TimeUnit.SECONDS));
      assertFalse(interpreter1.cancelled.get());
      assertEquals(retained, server.getRetainedExecutions());
      server.reconnect("localhost", 1234, "recovered");
      assertEquals("ERROR", server.interpret("session_1", className, "", recovery).code);
    } finally {
      server.cancel("session_1", Test1Interpreter.class.getName(), intpContext);
      sleepThread.join(5000);
    }
    assertTrue(interpreter1.cancelled.get());
    assertFalse(sleepThread.isAlive());
    assertEquals(retained, server.getRetainedExecutions());

    // getProgress
    assertEquals(10, server.getProgress("session_1", Test1Interpreter.class.getName(),
        intpContext));

    // before close -> thread of Test1Interpreter is running
    assertEquals(true, isThreadRunning(interpreter1.getScheduler().getName()));

    // close opened Test1Interpreter -> remove from interpreterGroup
    server.close("session_1", Test1Interpreter.class.getName());
    assertTrue(interpreter1.closed.get());
    assertTrue(server.getRetainedExecutions().isEmpty());
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());

    // close unopened Test2Interpreter -> keep in interpreterGroup
    server.close("session_1", Test2Interpreter.class.getName());
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());

    // // Close is async process
    Thread.sleep(100);
    // after close -> thread of Test1Interpreter is not running
    assertEquals(false, isThreadRunning(interpreter1.getScheduler().getName()));
  }

  private boolean isThreadRunning(String schedulerName) {
    boolean res = false;
    Set<Thread> threads = Thread.getAllStackTraces().keySet();
    for (Thread t : threads) {
      if (!t.getName().contains(schedulerName)) continue;
      res = true;
      break;
    }
    return res;
  }

  public static class Test1Interpreter extends Interpreter {

    AtomicBoolean cancelled = new AtomicBoolean();
    final CountDownLatch sleepStarted = new CountDownLatch(1);
    AtomicBoolean closed = new AtomicBoolean();

    public Test1Interpreter(Properties properties) {
      super(properties);
    }

    @Override
    public void open() {

    }

    @Override
    public InterpreterResult interpret(String st, InterpreterContext context) {
      if (st.equals("SINGLE_OUTPUT_SUCCESS")) {
        return new InterpreterResult(InterpreterResult.Code.SUCCESS, "SINGLE_OUTPUT_SUCCESS");
      } else if (st.equals("SINGLE_OUTPUT_ERROR")) {
        return new InterpreterResult(InterpreterResult.Code.ERROR, "SINGLE_OUTPUT_ERROR");
      } else if (st.equals("COMBO_OUTPUT_SUCCESS")) {
        try {
          context.out.write("INTERPRETER_OUT");
        } catch (IOException e) {
          LOGGER.error("IO Error", e);
        }
        return new InterpreterResult(InterpreterResult.Code.SUCCESS, "SINGLE_OUTPUT_SUCCESS");
      } else if (st.equals("SLEEP")) {
        sleepStarted.countDown();
        for (int count = 0; !cancelled.get() && count < 100; count++) {
          try {
            Thread.sleep(100);
          } catch (InterruptedException e) {
            return new InterpreterResult(InterpreterResult.Code.ERROR, "SLEEP_SUCCESS");
          }
        }
        return new InterpreterResult(InterpreterResult.Code.SUCCESS, "SLEEP_SUCCESS");
      }
      return null;
    }

    @Override
    public void cancel(InterpreterContext context) throws InterpreterException {
      cancelled.set(true);
    }

    @Override
    public FormType getFormType() throws InterpreterException {
      return FormType.NATIVE;
    }

    @Override
    public int getProgress(InterpreterContext context) throws InterpreterException {
      return 10;
    }

    @Override
    public void close() {
      closed.set(true);
    }

  }

  public static class Test2Interpreter extends Interpreter {


    public Test2Interpreter(Properties properties) {
      super(properties);
    }

    @Override
    public void open() {

    }

    @Override
    public InterpreterResult interpret(String st, InterpreterContext context) {
      return null;
    }

    @Override
    public void cancel(InterpreterContext context) throws InterpreterException {

    }

    @Override
    public FormType getFormType() throws InterpreterException {
      return FormType.NATIVE;
    }

    @Override
    public int getProgress(InterpreterContext context) throws InterpreterException {
      return 0;
    }

    @Override
    public void close() {

    }

  }
}
