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
import org.apache.zeppelin.interpreter.lifecycle.IdleInterpreterReclaimer;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreter;
import org.apache.zeppelin.scheduler.RemoteScheduler;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.scheduler.Job;
import org.apache.zeppelin.scheduler.Scheduler;
import org.apache.zeppelin.scheduler.SchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * ManagedInterpreterGroup runs under zeppelin server
 */
public class ManagedInterpreterGroup extends InterpreterGroup {

  private static final Logger LOGGER = LoggerFactory.getLogger(ManagedInterpreterGroup.class);

  private InterpreterSetting interpreterSetting;
  private final String owningNoteId;
  private volatile RemoteInterpreterProcess remoteInterpreterProcess;
  private volatile InterpreterProcessRegistry.Attachment attachment;
  private final Object interpreterProcessCreationLock = new Object();
  private final Map<String, Scheduler> remoteSchedulers = new HashMap<>();
  private final Map<ConfInterpreter, Scheduler> configSchedulers = new java.util.IdentityHashMap<>();
  private final Set<String> closingSessions = new HashSet<>();
  private final Map<String, String> sessionNotes = new HashMap<>();
  private volatile boolean detached;
  private volatile boolean closing;
  private final ZeppelinConfiguration zConf;
  private volatile long lastUsedTimeInMillis = System.currentTimeMillis();
  private volatile boolean launchingInterpreterProcess;

  /**
   * Create InterpreterGroup with given id and interpreterSetting, used in ZeppelinServer
   * @param id
   * @param interpreterSetting
   */
  ManagedInterpreterGroup(String id, InterpreterSetting interpreterSetting,
      ZeppelinConfiguration zConf) {
    this(id, interpreterSetting, zConf, null);
  }

  ManagedInterpreterGroup(String id, InterpreterSetting interpreterSetting,
      ZeppelinConfiguration zConf, String owningNoteId) {
    super(id);
    this.zConf = zConf;
    this.interpreterSetting = interpreterSetting;
    this.owningNoteId = owningNoteId;
  }

  boolean isOwnedByNote(String noteId) {
    return noteId.equals(owningNoteId);
  }

  public InterpreterSetting getInterpreterSetting() {
    return interpreterSetting;
  }

  public RemoteInterpreterProcess getOrCreateInterpreterProcess(String userName,
                                                                Properties properties)
      throws IOException {
    synchronized (interpreterProcessCreationLock) {
      try {
        if (detached || closing) {
          throw new IOException("Interpreter group is closed: " + id);
        }
        if (remoteInterpreterProcess == null) {
          LOGGER.info("Create InterpreterProcess for InterpreterGroup: {}", getId());
          launchingInterpreterProcess = true;
          InterpreterProcessRegistry registry = interpreterSetting.getProcessRegistry();
          RemoteInterpreterProcess process = interpreterSetting.createInterpreterProcess(
              id, userName, properties);
          remoteInterpreterProcess = process;
          try {
            attachment = registry.starting(this, process);
            if (detached || closing) {
              throw new IOException("Interpreter group closed before launch: " + id);
            }
            process.start(userName);
            if (detached || closing) {
              throw new IOException("Interpreter group closed during launch: " + id);
            }
            attachment.running();
            for (var execution : process.recoveredExecutions()) {
              attachment.restore(execution);
            }
            process.activateRecovery();
            process.init(zConf,
                IdleInterpreterReclaimer.processConfigurationOverrides(zConf, interpreterSetting));
            if (detached || closing) {
              throw new IOException("Interpreter group closed during initialization: " + id);
            }
            interpreterSetting.getRecoveryStorage().onInterpreterClientStart(process);
          } catch (IOException | RuntimeException e) {
            remoteInterpreterProcess = null;
            InterpreterProcessRegistry.Attachment failed = attachment;
            attachment = null;
            if (failed != null) {
              failed.failed();
              registry.retire(failed);
              try {
                process.stop();
              } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
              } finally {
                failed.stopped();
              }
            }
            throw e;
          }
        }
        return remoteInterpreterProcess;
      } finally {
        // Reset the idle clock before dropping the flag, so that this group is never momentarily
        // visible as idle with a timestamp from before the launch.
        onInterpreterUse();
        launchingInterpreterProcess = false;
      }
    }
  }

  /**
   * A launch takes a while - minutes for Spark on YARN - and counts as activity rather than as
   * idle time.
   *
   * @return whether a process is currently being launched for this group
   */
  public boolean isLaunchingInterpreterProcess() {
    return launchingInterpreterProcess;
  }

  /**
   * Records that this group has just been used, so that server side idle reclaim does not consider
   * it idle. A single volatile write on purpose: while a paragraph runs this is called on every
   * status poll of that paragraph.
   *
   * @see org.apache.zeppelin.interpreter.lifecycle.IdleInterpreterReclaimer
   */
  public void onInterpreterUse() {
    lastUsedTimeInMillis = System.currentTimeMillis();
  }

  public long getLastUsedTimeInMillis() {
    return lastUsedTimeInMillis;
  }

  public synchronized String beginExecution(RemoteInterpreter interpreter, InterpreterContext context) {
    String sessionId = interpreter.getSessionId();
    requireMember(sessionId, interpreter);
    String noteId = context.getNoteId();
    String paragraphId = context.getParagraphId();
    String owner = context.getAuthenticationInfo() == null ? null : context.getAuthenticationInfo().getUser();
    if (Boolean.parseBoolean(context.getStringLocalProperty("isRecover", "false"))) {
      return attachment.claimRecovery(sessionId, interpreter.getClassName(), context, owner);
    }
    return attachment.beginExecution(sessionId, noteId, paragraphId, owner,
        context.isPersonalized(), null).getExecutionId();
  }

  public String currentExecutionId(String sessionId, InterpreterContext context) {
    InterpreterProcessRegistry.Attachment current = attachment;
    return current == null ? null : current.currentId(sessionId, context);
  }

  public RemoteInterpreterProcess getInterpreterProcess() {
    return remoteInterpreterProcess;
  }

  public RemoteInterpreterProcess getRemoteInterpreterProcess() {
    return remoteInterpreterProcess;
  }


  /**
   * Close all interpreter instances in this group
   */
  @Override
  public void close() {
    closeProcess(null);
  }

  void closeProcess(RemoteInterpreterProcess expected) {
    List<String> snapshot;
    synchronized (this) {
      if (closing || detached || (expected != null && remoteInterpreterProcess != expected)) {
        return;
      }
      closing = true;
      snapshot = new ArrayList<>(sessions.keySet());
    }
    for (String sessionId : snapshot) {
      close(sessionId);
    }
    detachIfEmpty(null);
  }

  public synchronized Scheduler getOrCreateScheduler(RemoteInterpreter interpreter) {
    String sessionId = interpreter.getSessionId();
    requireMember(sessionId, interpreter);
    return remoteSchedulers.computeIfAbsent(sessionId, key ->
        SchedulerFactory.singleton().createOrGetScheduler(
            new RemoteScheduler("RemoteInterpreter-" + id + "-" + key + "-" + UUID.randomUUID(),
                interpreter)));
  }

  public synchronized Scheduler getOrCreateConfigScheduler(ConfInterpreter interpreter) {
    requireMember(interpreter.sessionId, interpreter);
    return configSchedulers.computeIfAbsent(interpreter, key ->
        SchedulerFactory.singleton().createOrGetFIFOScheduler(
            key.getClassName() + "-" + UUID.randomUUID()));
  }

  private void requireMember(String sessionId, Interpreter interpreter) {
    List<Interpreter> members = sessions.get(sessionId);
    if (members == null || !members.contains(interpreter)) {
      throw new IllegalStateException("Interpreter session is closed: " + sessionId);
    }
  }

  public void close(String sessionId) {
    closeSession(sessionId, null);
  }

  void closeSessionsOwnedBy(String noteId) {
    List<Interpreter> owners = new ArrayList<>();
    synchronized (this) {
      sessionNotes.forEach((sessionId, owner) -> {
        if (noteId.equals(owner)) {
          owners.add(sessions.get(sessionId).get(0));
        }
      });
    }
    owners.forEach(this::closeBoundSession);
  }

  void closeBoundSession(Interpreter member) {
    if (member instanceof RemoteInterpreter) {
      closeSession(((RemoteInterpreter) member).getSessionId(), member);
    } else if (member instanceof ConfInterpreter) {
      closeSession(((ConfInterpreter) member).sessionId, member);
    }
  }

  private void closeSession(String sessionId, Interpreter expected) {
    List<Interpreter> members;
    Map<Scheduler, Interpreter> acquired = new HashMap<>();
    synchronized (this) {
      if (expected != null && (!sessions.containsKey(sessionId)
          || !sessions.get(sessionId).contains(expected))) {
        return;
      }
      members = sessions.remove(sessionId);
      sessionNotes.remove(sessionId);
      if (members != null) {
        closingSessions.add(sessionId);
        for (Interpreter member : members) {
          Scheduler scheduler = member instanceof ConfInterpreter
              ? configSchedulers.remove(member) : remoteSchedulers.remove(sessionId);
          if (scheduler != null) {
            acquired.put(scheduler, member);
          }
        }
      }
    }
    if (members != null) {
      try {
        acquired.forEach(this::cancelJobs);
        close(members);
        InterpreterProcessRegistry.Attachment current = attachment;
        if (current != null) {
          current.forgetSession(sessionId);
        }
      } finally {
        try {
          for (Scheduler scheduler : acquired.keySet()) {
            SchedulerFactory.singleton().removeScheduler(scheduler.getName());
          }
        } finally {
          detachIfEmpty(sessionId);
        }
      }
    } else {
      detachIfEmpty(null);
    }
  }

  private void detachIfEmpty(String finishedSession) {
    synchronized (this) {
      // Publish session completion and the last-session detach as one transition.
      if (finishedSession != null) {
        closingSessions.remove(finishedSession);
      }
      if (detached || !sessions.isEmpty() || !closingSessions.isEmpty()) {
        if (finishedSession != null) {
          notifyAll();
        }
        return;
      }
      detached = true;
    }
    // A launching child must not become a new callback owner while detach waits for start().
    InterpreterProcessRegistry.Attachment pending = attachment;
    if (pending != null) {
      interpreterSetting.getProcessRegistry().retire(pending);
    }
    RemoteInterpreterProcess process;
    InterpreterProcessRegistry.Attachment retired;
    synchronized (interpreterProcessCreationLock) {
      process = remoteInterpreterProcess;
      retired = attachment;
      if (retired != null && retired != pending) {
        interpreterSetting.getProcessRegistry().retire(retired);
      }
      attachment = null;
      remoteInterpreterProcess = null;
    }
    interpreterSetting.removeInterpreterGroup(this);
    if (process != null) {
      try {
        process.stop();
      } finally {
        retired.stopped();
        try {
          interpreterSetting.getRecoveryStorage().onInterpreterClientStop(process);
        } catch (IOException e) {
          LOGGER.error("Fail to store recovery data", e);
        }
      }
    }
  }

  private void close(Collection<Interpreter> interpreters) {
    List<Thread> closeThreads = interpreters.stream()
            .map(interpreter -> new Thread(() ->
                    closeInterpreter(interpreter),
                    interpreter.getClass().getSimpleName() + "-close"))
            .peek(t -> t.setUncaughtExceptionHandler((th, e) ->
                    LOGGER.error("Interpreter close error", e)))
            .peek(Thread::start)
            .collect(Collectors.toList());

    for (Thread t : closeThreads) {
      try {
        t.join();
      } catch (InterruptedException e) {
        LOGGER.error("Can't wait interpreter close threads", e);
        Thread.currentThread().interrupt();
        break;
      }
    }
  }

  private void cancelJobs(Scheduler scheduler, Interpreter interpreter) {
    if (!Boolean.parseBoolean(interpreter.getProperty("zeppelin.interpreter.close.cancel_job", "true"))) {
      return;
    }
    for (Job<?> job : scheduler.getAllJobs()) {
      if (!job.isTerminated()) {
        try {
          job.abort();
          job.setStatus(Job.Status.ABORT);
        } catch (RuntimeException e) {
          LOGGER.warn("Failed to cancel job {} during session close", job.getId(), e);
        }
      }
    }
  }

  private void closeInterpreter(Interpreter interpreter) {
    try {
      LOGGER.info("Trying to close interpreter {}", interpreter.getClassName());
      interpreter.close();
    } catch (InterpreterException e) {
      LOGGER.warn("Fail to close interpreter {}", interpreter.getClassName(), e);
    }
  }

  synchronized boolean isSessionClosing(String sessionId) {
    return closing || detached || closingSessions.contains(sessionId);
  }

  public List<Interpreter> getOrCreateSession(String user, String sessionId) {
    return getOrCreateSession(user, sessionId, null);
  }

  synchronized List<Interpreter> getOrCreateSession(String user, String sessionId, String noteId) {
    if (isSessionClosing(sessionId)) {
      throw new IllegalStateException("Interpreter session is closing: " + sessionId);
    }
    if (sessions.containsKey(sessionId)) {
      return sessions.get(sessionId);
    } else {
      List<Interpreter> interpreters = interpreterSetting.createInterpreters(user, id, sessionId);
      for (Interpreter interpreter : interpreters) {
        interpreter.setInterpreterGroup(this);
      }
      LOGGER.info("Create Session: {} in InterpreterGroup: {} for user: {}", sessionId, id, user);
      sessions.put(sessionId, interpreters);
      if (noteId != null) {
        sessionNotes.put(sessionId, noteId);
      }
      return interpreters;
    }
  }

  @Override
  public boolean isEmpty() {
    return this.sessions.isEmpty();
  }
}
