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

package org.apache.zeppelin.scheduler;

import org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars;
import org.apache.zeppelin.interpreter.AbstractInterpreterTest;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreter;
import org.apache.zeppelin.resource.LocalResourcePool;
import org.apache.zeppelin.scheduler.Job.Status;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteSchedulerTest extends AbstractInterpreterTest {
  private InterpreterSetting interpreterSetting;
  private static final int CONCURRENT_JOB_SLEEP_MS = 3000;
  private String note1Id;

  @Override
  @BeforeEach
  public void setUp() throws Exception {
    super.setUp();
    note1Id = notebook.createNote("/note_1", AuthenticationInfo.ANONYMOUS);
    interpreterSetting = interpreterSettingManager.getInterpreterSettingByName("test");
  }

  @Test
  void remoteJobReportsRunningThenFinishes() throws Exception {
    RemoteInterpreter interpreter =
        (RemoteInterpreter) interpreterSetting.getInterpreter("user1", note1Id, "mock");
    interpreter.open();
    TestJob job = new TestJob("jobId", () -> interpret(interpreter, "jobId", 1000));
    interpreter.getScheduler().submit(job);

    assertTrue(job.running.await(10, TimeUnit.SECONDS));
    assertTrue(job.isRunning());
    assertTrue(job.completed.await(10, TimeUnit.SECONDS));
    assertEquals(Status.FINISHED, job.getStatus());
    assertEquals("1000", job.getReturn());
  }

  @Test
  void abortBeforeLocalDispatchPreservesPreviousResult() throws Exception {
    RemoteInterpreter interpreter =
        (RemoteInterpreter) interpreterSetting.getInterpreter("user1", note1Id, "mock");
    interpreter.open();
    // Limit only the local submission pool, not the RPC connections used for status polling.
    interpreter.setProperty(ConfVars.ZEPPELIN_INTERPRETER_CONNECTION_POOL_SIZE.getVarName(), "1");
    Scheduler scheduler = interpreter.getScheduler();

    CountDownLatch releaseFirst = new CountDownLatch(1);
    TestJob first = new TestJob("jobId1", () -> {
      String result = interpret(interpreter, "jobId1", 1000);
      assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
      return result;
    });
    TestJob second = new TestJob("jobId2", () -> interpret(interpreter, "jobId2", 1000));
    second.setResult("result2");

    scheduler.submit(first);
    scheduler.submit(second);
    try {
      assertTrue(first.running.await(10, TimeUnit.SECONDS));
      assertTrue(first.isRunning());
      assertEquals(Status.PENDING, second.getStatus());
      scheduler.cancel(second.getId());
    } finally {
      releaseFirst.countDown();
    }

    assertTrue(first.completed.await(10, TimeUnit.SECONDS));
    assertTrue(second.completed.await(10, TimeUnit.SECONDS));
    assertNotNull(first.getDateFinished());
    assertEquals(Status.FINISHED, first.getStatus());
    assertEquals("1000", first.getReturn());
    assertNull(second.getDateStarted());
    assertNull(second.getDateFinished());
    assertEquals(Status.ABORT, second.getStatus());
    assertEquals("result2", second.getReturn());
  }

  @Test
  void stopFromWorkerReleasesThatWorker() throws Exception {
    Scheduler scheduler = interpreterSetting.getInterpreter("user1", note1Id, "mock").getScheduler();
    AtomicReference<Thread> worker = new AtomicReference<>();
    TestJob job = new TestJob("stop", () -> {
      worker.set(Thread.currentThread());
      scheduler.stop();
      return "stopped";
    });
    scheduler.submit(job);
    assertTrue(job.completed.await(5, TimeUnit.SECONDS), "stop must not wait on its own worker");
    assertEquals("stopped", job.getReturn());
    worker.get().join(TimeUnit.SECONDS.toMillis(5));
    assertFalse(worker.get().isAlive(), "stop must release the submission pool");
  }

  @Test
  void testParallelExecution_bothJobsRunConcurrently() throws Exception {
    final RemoteInterpreter intpA =
        (RemoteInterpreter) interpreterSetting.getInterpreter("user1", note1Id, "mock");
    // enable parallel execution on the remote interpreter side so that the two jobs
    // are not serialized by the interpreter's own scheduler. RemoteScheduler itself must
    // stay interpreter-neutral: no JDBC-specific property is needed to unlock concurrency.
    intpA.setProperty("parallel", "true");
    intpA.open();

    Scheduler scheduler = intpA.getScheduler();

    TestJob job1 = new TestJob("jobId1", () -> interpret(intpA, "jobId1", CONCURRENT_JOB_SLEEP_MS));
    TestJob job2 = new TestJob("jobId2", () -> interpret(intpA, "jobId2", CONCURRENT_JOB_SLEEP_MS));

    scheduler.submit(job1);
    scheduler.submit(job2);
    assertTrue(job1.running.await(10, TimeUnit.SECONDS));
    assertTrue(job2.running.await(10, TimeUnit.SECONDS));
    assertTrue(job1.isRunning() && job2.isRunning(), "both jobs should be RUNNING at the same time");
    assertTrue(job1.completed.await(10, TimeUnit.SECONDS));
    assertTrue(job2.completed.await(10, TimeUnit.SECONDS));
    assertEquals(Status.FINISHED, job1.getStatus());
    assertEquals(Status.FINISHED, job2.getStatus());
  }

  private String interpret(RemoteInterpreter interpreter, String id, int millis) throws Exception {
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId(note1Id)
        .setParagraphId(id)
        .setResourcePool(new LocalResourcePool("pool-" + id))
        .build();
    return interpreter.interpret(String.valueOf(millis), context).message().get(0).getData();
  }

  private static class TestJob extends Job<String> implements JobListener {
    final CountDownLatch running = new CountDownLatch(1);
    final CountDownLatch completed = new CountDownLatch(1);
    private final Callable<String> body;
    private String result;

    TestJob(String id, Callable<String> body) {
      super(id, id, null);
      this.body = body;
      setListener(this);
    }

    @Override
    public void onStatusChange(Job<?> job, Status before, Status after) {
      if (after == Status.RUNNING) {
        running.countDown();
      } else if (after.isCompleted()) {
        completed.countDown();
      }
    }

    @Override
    public void onProgressUpdate(Job<?> job, int progress) {
    }

    @Override
    public String getReturn() {
      return result;
    }

    @Override
    public int progress() {
      return 0;
    }

    @Override
    public Map<String, Object> info() {
      return null;
    }

    @Override
    protected String jobRun() throws Exception {
      return body.call();
    }

    @Override
    protected boolean jobAbort() {
      return true;
    }

    @Override
    public void setResult(String result) {
      this.result = result;
    }
  }

}
