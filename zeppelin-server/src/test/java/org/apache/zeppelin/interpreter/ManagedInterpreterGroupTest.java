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

package org.apache.zeppelin.interpreter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.ProcessIdentity;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.recovery.RecoveryStorage;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterRunningProcess;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.eclipse.aether.RepositoryException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;


class ManagedInterpreterGroupTest {

  private InterpreterSetting interpreterSetting;
  private ZeppelinConfiguration zConf;
  private RemoteInterpreterEventServer server;

  @AfterEach
  void stopEvents() {
    server.stop();
  }

  @BeforeEach
  public void setUp() throws IOException, RepositoryException {
    zConf = ZeppelinConfiguration.load();
    server = new RemoteInterpreterEventServer(zConf, mock(InterpreterSettingManager.class));
    InterpreterOption interpreterOption = new InterpreterOption();
    interpreterOption.setPerUser(InterpreterOption.SCOPED);
    InterpreterInfo interpreterInfo1 = new InterpreterInfo(EchoInterpreter.class.getName(),
        "echo", true, new HashMap<String, Object>(), new HashMap<String, Object>());
    InterpreterInfo interpreterInfo2 = new InterpreterInfo(DoubleEchoInterpreter.class.getName(),
        "double_echo", false, new HashMap<String, Object>(), new HashMap<String, Object>());
    List<InterpreterInfo> interpreterInfos = new ArrayList<>();
    interpreterInfos.add(interpreterInfo1);
    interpreterInfos.add(interpreterInfo2);
    interpreterSetting = new InterpreterSetting.Builder()
        .setId("id")
        .setRemoteInterpreterEventServer(server)
        .setName("test")
        .setGroup("test")
        .setInterpreterInfos(interpreterInfos)
        .setOption(interpreterOption)
        .setConf(zConf)
        .create();
  }

  @Test
  void testInterpreterGroup() {
    ManagedInterpreterGroup interpreterGroup =
        new ManagedInterpreterGroup("group_1", interpreterSetting, zConf);
    assertEquals(0, interpreterGroup.getSessionNum());

    // create session_1
    List<Interpreter> interpreters = interpreterGroup.getOrCreateSession("user1", "session_1");
    assertEquals(3, interpreters.size());
    assertEquals(EchoInterpreter.class.getName(), interpreters.get(0).getClassName());
    assertEquals(DoubleEchoInterpreter.class.getName(), interpreters.get(1).getClassName());
    assertEquals(1, interpreterGroup.getSessionNum());

    // get the same interpreters when interpreterGroup.getOrCreateSession is invoked again
    assertEquals(interpreters, interpreterGroup.getOrCreateSession("user1", "session_1"));
    assertEquals(1, interpreterGroup.getSessionNum());

    // create session_2
    List<Interpreter> interpreters2 = interpreterGroup.getOrCreateSession("user1", "session_2");
    assertEquals(3, interpreters2.size());
    assertEquals(EchoInterpreter.class.getName(), interpreters2.get(0).getClassName());
    assertEquals(DoubleEchoInterpreter.class.getName(), interpreters2.get(1).getClassName());
    assertEquals(2, interpreterGroup.getSessionNum());

    // close session_1
    interpreterGroup.close("session_1");
    assertEquals(1, interpreterGroup.getSessionNum());

    // close InterpreterGroup
    interpreterGroup.close();
    assertEquals(0, interpreterGroup.getSessionNum());
  }

  @Test
  void retiredCallbacksCannotRedirectOrCloseReplacement() throws Exception {
    InterpreterSetting setting = spy(interpreterSetting);
    setting.setRecoveryStorage(mock(RecoveryStorage.class));
    ExecutionContext context = new ExecutionContext("user", "note", "test");
    ManagedInterpreterGroup original = setting.getOrCreateInterpreterGroup(context);
    RemoteInterpreterProcess old = process(original.getId());
    RemoteInterpreterProcess current = process(original.getId());
    doReturn(old, current).when(setting).createInterpreterProcess(any(), any(), any());
    original.getOrCreateInterpreterProcess("user", new Properties());
    original.close();
    assertNull(setting.getInterpreterGroup(context));
    assertThrows(IllegalStateException.class, () -> original.getOrCreateSession("user", "user"));
    ManagedInterpreterGroup replacement = setting.getOrCreateInterpreterGroup(context);
    RegisterInfo request = new RegisterInfo("current", 1234, current.getRegistrationId());
    doAnswer(call -> {
      server.registerInterpreterProcess(request);
      return null;
    }).when(current).start("user");
    replacement.getOrCreateInterpreterProcess("user", new Properties());
    try {
      server.registerInterpreterProcess(request);
      assertThrows(InterpreterRPCException.class, () -> server.registerInterpreterProcess(
          new RegisterInfo("conflicting", 1234, current.getRegistrationId())));
      assertThrows(InterpreterRPCException.class,
          () -> server.registerInterpreterProcess(new RegisterInfo("old", 4567, old.getRegistrationId())));
      verify(current).processStarted(1234, "current");
      verify(current, never()).processStarted(4567, "old");
      server.unRegisterInterpreterProcess(old.getRegistrationId());
      assertSame(replacement, setting.getInterpreterGroup(context));
      verify(current, never()).stop();
      server.unRegisterInterpreterProcess(current.getRegistrationId());
      assertNull(setting.getInterpreterGroup(context));
      verify(current).stop();
    } finally {
      setting.close();
    }
  }

  private RemoteInterpreterProcess process(String groupId) {
    RemoteInterpreterProcess process = spy(new RemoteInterpreterRunningProcess(
        "test", groupId, 1000, 1, "localhost", 0, "localhost", 0, false));
    doNothing().when(process).init(any(), any());
    doNothing().when(process).processStarted(org.mockito.ArgumentMatchers.anyInt(), any());
    doNothing().when(process).stop();
    return process;
  }

  @Test
  @Timeout(15)
  void closeWhileLaunchingDoesNotPublishTheProcess() throws Exception {
    InterpreterSetting setting = spy(interpreterSetting);
    RecoveryStorage storage = mock(RecoveryStorage.class);
    setting.setRecoveryStorage(storage);
    var context = new ExecutionContext("u", "n", "test");
    var group = setting.getOrCreateInterpreterGroup(context);
    var process = process(group.getId());
    doReturn(process).when(setting).createInterpreterProcess(any(), any(), any());
    CountDownLatch starting = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(call -> {
      starting.countDown();
      release.await();
      return null;
    }).when(process).start("user");
    var launch = new java.util.concurrent.FutureTask<>(() ->
        group.getOrCreateInterpreterProcess("user", new Properties()));
    new Thread(launch).start();
    Thread close = new Thread(group::close);
    try {
      assertTrue(starting.await(5, TimeUnit.SECONDS));
      close.start();
      org.awaitility.Awaitility.await().until(() -> close.getState() == Thread.State.BLOCKED
          && group.isSessionClosing("user"));
      assertThrows(InterpreterRPCException.class, () -> server.registerInterpreterProcess(
          new RegisterInfo("late", 9999, process.getRegistrationId())));
    } finally {
      release.countDown();
      close.join();
    }
    assertTrue(assertThrows(java.util.concurrent.ExecutionException.class,
        launch::get).getCause() instanceof IOException);
    verify(process).stop();
    verify(storage, never()).onInterpreterClientStart(any());
    assertNull(setting.getInterpreterGroup(context));
  }

  @Test
  void failedLaunchRetiresCallbackBeforeStoppingAndAllowsFreshLaunch() throws Exception {
    InterpreterSetting setting = spy(interpreterSetting);
    setting.setRecoveryStorage(mock(RecoveryStorage.class));
    var group = setting.getOrCreateInterpreterGroup(new ExecutionContext("user", "note", "test"));
    RemoteInterpreterProcess failed = process(group.getId());
    RemoteInterpreterProcess replacement = process(group.getId());
    doReturn(failed, replacement).when(setting).createInterpreterProcess(any(), any(), any());
    org.mockito.Mockito.doThrow(new IllegalStateException("start failed")).when(failed).start("user");
    doAnswer(call -> {
      assertThrows(InterpreterRPCException.class, () -> server.registerInterpreterProcess(
          new RegisterInfo("late", 1234, failed.getRegistrationId())));
      return null;
    }).when(failed).stop();
    try {
      assertThrows(IllegalStateException.class,
          () -> group.getOrCreateInterpreterProcess("user", new Properties()));
      verify(failed).stop();
      assertNull(group.getInterpreterProcess());
      assertSame(replacement, group.getOrCreateInterpreterProcess("user", new Properties()));
      assertSame(group, server.getProcessRegistry().require(
          new ProcessIdentity(group.getId(), replacement.getRegistrationId())));
    } finally {
      setting.close();
    }
  }

  @Test
  void recoveryClaimMustMatchUserSessionAndLatestGeneration() {
    var registry = server.getProcessRegistry();
    var group = interpreterSetting.getOrCreateInterpreterGroup(new ExecutionContext("u", "n", "test"));
    var owner = registry.starting(group, process(group.getId()));
    owner.running();
    var context = InterpreterContext.builder().setNoteId("n").setParagraphId("p")
        .setPersonalized(true).setAuthenticationInfo(new org.apache.zeppelin.user.AuthenticationInfo("a"))
        .build();
    for (String id : List.of("old", "current")) {
      owner.restore(new org.apache.zeppelin.interpreter.thrift.RecoveredExecution(
          "n", "p", id, "session", "echo", "a", true));
    }
    assertThrows(IllegalStateException.class, () -> owner.claimRecovery("other", "echo", context, "a"));
    assertThrows(IllegalStateException.class, () -> owner.claimRecovery("session", "echo", context, "b"));
    assertThrows(IllegalStateException.class, () -> owner.claimRecovery("session", "sql", context, "a"));
    assertEquals("current", owner.claimRecovery("session", "echo", context, "a"));
    assertThrows(IllegalStateException.class, () -> owner.claimRecovery("session", "echo", context, "a"));
    registry.retire(owner);
    interpreterSetting.close();
  }

  @Test
  void processAndExecutionOwnersAreValidatedIndependently() throws Exception {
    var registry = server.getProcessRegistry();
    var group = interpreterSetting.getOrCreateInterpreterGroup(new ExecutionContext("u", "n", "test"));
    var process = process(group.getId());
    var owner = registry.starting(group, process);
    var identity = new ProcessIdentity(group.getId(), process.getRegistrationId());
    assertThrows(InterpreterRPCException.class, () -> registry.require(identity));
    owner.running();
    assertThrows(InterpreterRPCException.class, () -> registry.require(
        new ProcessIdentity("other", process.getRegistrationId())));
    var alice = owner.beginExecution("s", "n", "p", "alice", true, null);
    var handle = registry.requireExecution(identity, alice);
    var bob = owner.beginExecution("s", "n", "p", "bob", true, null);
    assertSame(handle, registry.requireExecution(identity, alice));
    var later = owner.beginExecution("s", "n", "p", "alice", true, null);
    assertThrows(IllegalStateException.class, handle::requireCurrent);
    assertThrows(InterpreterRPCException.class, () -> registry.require(identity, alice));
    assertSame(group, registry.require(identity, bob));
    assertSame(group, registry.require(identity, later));
    registry.forgetNote("n");
    assertThrows(InterpreterRPCException.class, () -> registry.require(identity, later));
    var afterDelete = owner.beginExecution("s", "new", "p", null);
    owner.forgetSession("s");
    assertThrows(InterpreterRPCException.class, () -> registry.require(identity, afterDelete));
    registry.retire(owner);
    assertThrows(IllegalStateException.class, owner::running);
    owner.stopped();
    assertEquals(InterpreterProcessRegistry.State.STOPPED, owner.state());
    interpreterSetting.close();
  }

  @Test
  void failedJobCancellationDoesNotStrandClosingGroup() throws Exception {
    InterpreterSetting setting = spy(interpreterSetting);
    setting.setRecoveryStorage(mock(RecoveryStorage.class));
    ExecutionContext context = new ExecutionContext("user", "note", "test");
    ManagedInterpreterGroup group = setting.getOrCreateInterpreterGroup(context);
    RemoteInterpreterProcess process = process(group.getId());
    doReturn(process).when(setting).createInterpreterProcess(any(), any(), any());
    group.getOrCreateInterpreterProcess("user", new Properties());
    var scheduler = setting.getDefaultInterpreter(context).getScheduler();
    var job = mock(org.apache.zeppelin.scheduler.Job.class);
    when(job.getId()).thenReturn("pending");
    org.mockito.Mockito.doThrow(new IllegalStateException("cancel failed")).when(job).abort();
    synchronized (job) {
      scheduler.submit(job);
      group.close();
    }
    verify(job).abort();
    verify(process).stop();
    assertNull(setting.getInterpreterGroup(context));
    assertNotSame(group, setting.getOrCreateInterpreterGroup(context));
    setting.close();
  }

  @Test
  void oldParagraphCannotCloseReopenedScopedSession() {
    ExecutionContext context = new ExecutionContext("user", "note", "test");
    ManagedInterpreterGroup group = interpreterSetting.getOrCreateInterpreterGroup(context);
    group.getOrCreateSession("other", "other");
    Interpreter old = interpreterSetting.getDefaultInterpreter(context);
    var previous = old.getScheduler();
    var config = group.get("user").get(2);
    var configScheduler = config.getScheduler();
    group.closeBoundSession(old);
    Interpreter replacement = interpreterSetting.getDefaultInterpreter(context);
    group.closeBoundSession(old);
    assertSame(replacement, interpreterSetting.getDefaultInterpreter(context));
    assertNotSame(previous, replacement.getScheduler());
    assertNotSame(configScheduler, group.get("user").get(2).getScheduler());
    assertThrows(IllegalStateException.class, old::getScheduler);
    assertThrows(IllegalStateException.class, config::getScheduler);
    interpreterSetting.close();
  }

  @Test
  void replacementSurvivesPreviousProcessShutdown() throws Exception {
    InterpreterSetting setting = spy(interpreterSetting);
    setting.setRecoveryStorage(mock(RecoveryStorage.class));
    ExecutionContext context = new ExecutionContext("user", "note", "test");
    RemoteInterpreterProcess process = process(setting.getOrCreateInterpreterGroup(context).getId());
    doReturn(process).when(setting).createInterpreterProcess(any(), any(), any());
    Interpreter first = setting.getDefaultInterpreter(context);
    ManagedInterpreterGroup original = (ManagedInterpreterGroup) first.getInterpreterGroup();
    original.getOrCreateInterpreterProcess("user", new Properties());

    // Reuse the same logical key after detachment but before the old stop returns.
    AtomicReference<Interpreter> replacement = new AtomicReference<>();
    doAnswer(call -> {
      replacement.set(setting.getDefaultInterpreter(context));
      return null;
    }).when(process).stop();
    try {
      setting.closeInterpreters(context);
      assertNotSame(first, replacement.get());
      assertSame(replacement.get(), setting.getDefaultInterpreter(context));
      original.close("user");
      assertSame(replacement.get(), setting.getDefaultInterpreter(context));
    } finally {
      setting.close();
    }
  }

  @Test
  void closingUnusedSessionDoesNotStopAnotherGroupsSchedulerWithSameLogicalKey() {
    ExecutionContext context = new ExecutionContext("user", "note", "test");
    Interpreter active = interpreterSetting.getDefaultInterpreter(context);
    ManagedInterpreterGroup other = new ManagedInterpreterGroup(
        active.getInterpreterGroup().getId(), interpreterSetting, zConf);
    other.getOrCreateSession("user", "user");
    try {
      var scheduler = active.getScheduler();
      other.close();
      assertSame(scheduler, active.getScheduler());
      assertSame(active, interpreterSetting.getDefaultInterpreter(context));
    } finally {
      interpreterSetting.close();
    }
  }

  @Test
  @Timeout(30)
  void close_doesNotDeadlockWithConcurrentOpen() throws Exception {
    ManagedInterpreterGroup group =
        new ManagedInterpreterGroup("g1", interpreterSetting, zConf);

    LockProbeInterpreter probe = new LockProbeInterpreter(new Properties());
    probe.setInterpreterGroup(group);
    List<Interpreter> s1 = new ArrayList<>();
    s1.add(probe);
    group.sessions.put("s1", s1);

    CountDownLatch openerHasIntp = new CountDownLatch(1);

    // "opener": mirrors open() lock ordering (interpreter -> group).
    Thread opener = new Thread(() -> {
      synchronized (probe) {                        // interpreter monitor
        openerHasIntp.countDown();
        try {
          // wait until the close worker is blocked trying to take the interpreter monitor, which
          // means the closer is holding the group monitor inside close(String).
          probe.closeReached.await();
          Thread w;
          while ((w = probe.worker) == null || w.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
        group.getOrCreateSession("u", "s2");        // needs the group monitor
      }
    }, "deadlock-opener");
    opener.setDaemon(true);

    // "closer": the real method under test.
    Thread closer = new Thread(() -> group.close("s1"), "deadlock-closer");
    closer.setDaemon(true);

    opener.start();
    assertTrue(openerHasIntp.await(5, TimeUnit.SECONDS),
        "opener failed to acquire the interpreter monitor");
    closer.start();

    opener.join(TimeUnit.SECONDS.toMillis(10));
    closer.join(TimeUnit.SECONDS.toMillis(10));

    if (opener.isAlive() || closer.isAlive()) {
      long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
      fail("Deadlock: ManagedInterpreterGroup.close() holds the group monitor while joining the "
          + "close-worker thread, which needs the interpreter monitor held by the concurrent "
          + "open(). opener.alive=" + opener.isAlive() + ", closer.alive=" + closer.isAlive()
          + ", jvmDetectedMonitorDeadlock=" + (deadlocked != null));
    }
  }

  /**
   * Minimal interpreter whose close() takes its own monitor, like RemoteInterpreter does via
   * getOrCreateInterpreterProcess(). It signals when the close worker reaches the monitor so the
   * test can force the interleaving deterministically.
   */
  private static class LockProbeInterpreter extends Interpreter {

    final CountDownLatch closeReached = new CountDownLatch(1);
    volatile Thread worker;

    LockProbeInterpreter(Properties properties) {
      super(properties);
    }

    @Override
    public void close() {
      worker = Thread.currentThread();
      closeReached.countDown();
      synchronized (this) {
      }
    }

    @Override
    public void open() {
    }

    @Override
    public InterpreterResult interpret(String st, InterpreterContext context) {
      return null;
    }

    @Override
    public void cancel(InterpreterContext context) {
    }

    @Override
    public FormType getFormType() {
      return FormType.NATIVE;
    }

    @Override
    public int getProgress(InterpreterContext context) {
      return 0;
    }
  }
}
