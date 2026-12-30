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

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class InterpreterSessionAcquisitionTest {
  private final ExecutionContext context = new ExecutionContext("user", "note", "test");
  private final CountDownLatch releaseClose = new CountDownLatch(1);
  private InterpreterSetting setting;
  private ManagedInterpreterGroup original;
  private FutureTask<Void> closing;

  @BeforeEach
  void blockSessionClose() throws Exception {
    InterpreterOption option = new InterpreterOption();
    option.setPerUser(InterpreterOption.SCOPED);
    setting = new InterpreterSetting.Builder().setName("test").setGroup("test")
        .setInterpreterInfos(List.of(new InterpreterInfo(EchoInterpreter.class.getName(),
            "echo", true, new HashMap<>(), new HashMap<>())))
        .setOption(option).setConf(ZeppelinConfiguration.load()).create();
    setting.setProperty(ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT.getVarName(), "30000");
    original = setting.getOrCreateInterpreterGroup(context);
    CountDownLatch started = new CountDownLatch(1);
    Interpreter member = mock(Interpreter.class);
    doAnswer(call -> {
      started.countDown();
      releaseClose.await();
      return null;
    }).when(member).close();
    original.put("user", List.of(member));
    closing = new FutureTask<>(() -> original.close("user"), null);
    new Thread(closing).start();
    assertTrue(started.await(5, SECONDS));
  }

  @AfterEach
  void finishClose() throws Exception {
    releaseClose.countDown();
    closing.get(5, SECONDS);
    setting.close();
  }

  private Thread startWaiting(FutureTask<?> acquisition) {
    Thread thread = new Thread(acquisition);
    thread.start();
    await().atMost(5, SECONDS).until(() -> thread.getState() == Thread.State.TIMED_WAITING);
    return thread;
  }

  @Test
  void reacquiresReplacementAfterLastSessionCloses() throws Exception {
    FutureTask<Interpreter> acquisition = new FutureTask<>(() -> setting.getDefaultInterpreter(context));
    startWaiting(acquisition);
    assertThrows(IllegalStateException.class, () -> original.getOrCreateSession("user", "user"));
    releaseClose.countDown();
    Interpreter current = acquisition.get(5, SECONDS);
    assertNotSame(original, current.getInterpreterGroup());
    assertSame(current, setting.getDefaultInterpreter(context));
    assertThrows(IllegalStateException.class, () -> original.getOrCreateSession("user", "user"));
  }

  @Test
  void otherSessionCanOpenWhileWaitingAndKeepsGroupAlive() throws Exception {
    FutureTask<Interpreter> acquisition = new FutureTask<>(() -> setting.getDefaultInterpreter(context));
    startWaiting(acquisition);
    ExecutionContext other = new ExecutionContext("other", "note", "test");
    FutureTask<Interpreter> concurrent = new FutureTask<>(() -> setting.getDefaultInterpreter(other));
    new Thread(concurrent).start();
    Interpreter otherMember = concurrent.get(5, SECONDS);
    assertFalse(acquisition.isDone());
    releaseClose.countDown();
    assertSame(original, acquisition.get(5, SECONDS).getInterpreterGroup());
    assertSame(otherMember, setting.getDefaultInterpreter(other));
  }

  @Test
  void timeoutDoesNotReopenClosingSession() throws Exception {
    setting.setProperty(ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT.getVarName(), "25");
    FutureTask<IllegalStateException> acquisition = new FutureTask<>(() -> assertThrows(
        IllegalStateException.class, () -> setting.getDefaultInterpreter(context)));
    long start = System.nanoTime();
    new Thread(acquisition).start();
    assertTrue(acquisition.get(5, SECONDS).getMessage().contains("Timed out"));
    assertTrue(System.nanoTime() - start >= MILLISECONDS.toNanos(25));
    assertSame(original, setting.getInterpreterGroup(context));
    assertNull(original.get("user"));
  }

  @Test
  void interruptionPreservesInterruptStatusAndDoesNotReopen() throws Exception {
    FutureTask<Boolean> acquisition = new FutureTask<>(() -> {
      IllegalStateException error = assertThrows(IllegalStateException.class,
          () -> setting.getDefaultInterpreter(context));
      assertTrue(error.getCause() instanceof InterruptedException);
      return Thread.currentThread().isInterrupted();
    });
    startWaiting(acquisition).interrupt();
    assertTrue(acquisition.get(5, SECONDS));
    assertSame(original, setting.getInterpreterGroup(context));
    assertNull(original.get("user"));
  }
}
