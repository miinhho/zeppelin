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

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.thrift.ExecutionIdentity;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.ProcessIdentity;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.RecoveredExecution;

/** Index of callback owners for one event server. Only the owning group starts/stops a process. */
public final class InterpreterProcessRegistry {
  private final Map<String, Attachment> processes = new ConcurrentHashMap<>();
  private final Map<String, Execution> byExecutionId = new ConcurrentHashMap<>();
  private final Map<String, Map<Slot, Execution>> executions = new ConcurrentHashMap<>();

  private static final class Slot {
    final String paragraphId;
    final String user;

    Slot(String paragraphId, String user) {
      this.paragraphId = paragraphId;
      this.user = user;
    }

    @Override
    public boolean equals(Object other) {
      if (!(other instanceof Slot)) {
        return false;
      }
      Slot slot = (Slot) other;
      return paragraphId.equals(slot.paragraphId) && Objects.equals(user, slot.user);
    }

    @Override
    public int hashCode() {
      return 31 * paragraphId.hashCode() + Objects.hashCode(user);
    }
  }

  enum State { CREATED, STARTING, REGISTERED, RUNNING, FAILED, STOPPING, STOPPED }

  Attachment starting(ManagedInterpreterGroup group, RemoteInterpreterProcess process) {
    Attachment owner = new Attachment(group, process);
    owner.transition(State.CREATED, State.STARTING);
    if (processes.putIfAbsent(process.getRegistrationId(), owner) != null) {
      throw new IllegalStateException("Process already attached: " + group.getId());
    }
    return owner;
  }

  void register(RegisterInfo info) throws InterpreterRPCException {
    String id = info.getRegistrationId();
    Attachment owner = id == null ? null : processes.get(id);
    if (owner == null) {
      throw new InterpreterRPCException("Unknown interpreter process registration");
    }
    owner.register(info);
  }

  void unregister(String id) {
    Attachment owner = id == null ? null : processes.get(id);
    if (owner != null && retire(owner)) {
      owner.group.closeProcess(owner.process);
    }
  }

  boolean retire(Attachment owner) {
    synchronized (owner) {
      if (!processes.remove(owner.process.getRegistrationId(), owner)) {
        return false;
      }
      owner.state = State.STOPPING;
      owner.forgetSession(null);
      return true;
    }
  }

  private Attachment lookup(ProcessIdentity identity) throws InterpreterRPCException {
    Attachment owner = identity == null || identity.getRegistrationId() == null ? null
        : processes.get(identity.getRegistrationId());
    if (owner == null || owner.state != State.RUNNING
        || !owner.group.getId().equals(identity.getInterpreterGroupId())) {
      throw new InterpreterRPCException("Stale or mismatched interpreter process");
    }
    return owner;
  }

  public ManagedInterpreterGroup require(ProcessIdentity identity) throws InterpreterRPCException {
    return lookup(identity).group;
  }

  public ManagedInterpreterGroup require(ProcessIdentity process, ExecutionIdentity identity)
      throws InterpreterRPCException {
    return requireExecution(process, identity).owner.group;
  }

  public Execution requireExecution(ProcessIdentity process, ExecutionIdentity identity)
      throws InterpreterRPCException {
    Attachment owner = lookup(process);
    Execution current = identity == null || identity.getExecutionId() == null ? null
        : byExecutionId.get(identity.getExecutionId());
    if (current == null || current.owner != owner || !current.noteId.equals(identity.getNoteId())
        || !current.slot.paragraphId.equals(identity.getParagraphId())) {
      throw new InterpreterRPCException("Stale or mismatched paragraph execution");
    }
    return current;
  }

  void forgetNote(String noteId) {
    executions.computeIfPresent(noteId, (key, note) -> {
      note.values().forEach(Execution::invalidate);
      return null;
    });
  }

  /** Retained until rerun or teardown: streaming output may outlive the interpret RPC. */
  public final class Execution {
    private final Attachment owner;
    private final String sessionId;
    private final String noteId;
    private final Slot slot;
    private final String executionOwner;
    private String recoverableClass;
    private final String id;

    private Execution(Attachment owner, String sessionId, String noteId, Slot slot,
                      String executionOwner, String id) {
      this.owner = owner;
      this.sessionId = sessionId;
      this.noteId = noteId;
      this.slot = slot;
      this.executionOwner = executionOwner;
      this.id = id;
    }

    private void invalidate() {
      byExecutionId.remove(id, this);
      owner.active.remove(id, this);
    }

    public String getExecutionOwner() {
      return executionOwner;
    }

    public String getNoteId() {
      return noteId;
    }

    public String getParagraphId() {
      return slot.paragraphId;
    }

    public void requireCurrent() {
      if (owner.state != State.RUNNING || byExecutionId.get(id) != this) {
        throw new IllegalStateException("Retired paragraph execution: " + slot.paragraphId);
      }
    }
  }

  /** One launch or recovered connection. Never hold its monitor over a blocking start or stop. */
  final class Attachment {
    private final ManagedInterpreterGroup group;
    private final RemoteInterpreterProcess process;
    private volatile State state = State.CREATED;
    private String registeredHost;
    private int registeredPort;
    private final Map<String, Execution> active = new ConcurrentHashMap<>();

    private Attachment(ManagedInterpreterGroup group, RemoteInterpreterProcess process) {
      this.group = group;
      this.process = process;
    }

    State state() {
      return state;
    }

    private synchronized void transition(State expected, State next) {
      if (state != expected) {
        throw new IllegalStateException("Illegal interpreter transition: " + state + " -> " + next);
      }
      state = next;
    }

    private synchronized void register(RegisterInfo info) throws InterpreterRPCException {
      // A lost acknowledgement can cause the child to retry the same registration.
      if ((state == State.REGISTERED || state == State.RUNNING) && registeredHost != null
          && registeredHost.equals(info.getHost()) && registeredPort == info.getPort()) {
        return;
      }
      if (state != State.STARTING) {
        throw new InterpreterRPCException("Interpreter registration not allowed in " + state);
      }
      process.processStarted(info.getPort(), info.getHost());
      registeredHost = info.getHost();
      registeredPort = info.getPort();
      state = State.REGISTERED;
    }

    synchronized void running() {
      // An existing endpoint or recovered process requires no launcher handshake.
      transition(state == State.STARTING ? State.STARTING : State.REGISTERED, State.RUNNING);
    }

    synchronized void failed() {
      if (state != State.STOPPING) {
        state = State.FAILED;
      }
    }

    void stopped() {
      transition(State.STOPPING, State.STOPPED);
    }

    ExecutionIdentity beginExecution(String sessionId, String noteId, String paragraphId,
                                     String executionOwner) {
      return beginExecution(sessionId, noteId, paragraphId, executionOwner, false, null);
    }

    synchronized ExecutionIdentity beginExecution(String sessionId, String noteId, String paragraphId,
        String executionOwner, boolean personalized, String recoveredId) {
      if (state != State.RUNNING) {
        throw new IllegalStateException("Process is not running: " + state);
      }
      String id = recoveredId == null ? UUID.randomUUID().toString() : recoveredId;
      Slot slot = new Slot(paragraphId, personalized ? executionOwner : null);
      Execution execution = new Execution(this, sessionId, noteId, slot, executionOwner, id);
      executions.compute(noteId, (key, note) -> {
        if (note == null) {
          note = new ConcurrentHashMap<>();
        }
        if (byExecutionId.putIfAbsent(id, execution) != null) {
          throw new IllegalStateException("Duplicate execution ID");
        }
        active.put(id, execution);
        Execution previous = note.put(slot, execution);
        if (previous != null) {
          previous.invalidate();
        }
        return note;
      });
      return new ExecutionIdentity(noteId, paragraphId, id);
    }

    synchronized void restore(RecoveredExecution previous) {
      beginExecution(previous.getSessionId(), previous.getNoteId(), previous.getParagraphId(),
          previous.getOwner(), previous.isPersonalized(), previous.getExecutionId());
      Execution execution = active.get(previous.getExecutionId());
      if (execution != null) {
        execution.recoverableClass = previous.getClassName();
      }
    }

    synchronized String claimRecovery(String sessionId, String className, InterpreterContext context,
                                      String user) {
      String id = currentId(sessionId, context);
      Execution execution = id == null ? null : active.get(id);
      if (execution == null || !className.equals(execution.recoverableClass)
          || !Objects.equals(user, execution.executionOwner)) {
        throw new IllegalStateException("No matching execution to recover: " + context.getParagraphId());
      }
      execution.recoverableClass = null;
      return id;
    }

    String currentId(String sessionId, InterpreterContext context) {
      if (context.getNoteId() == null || context.getParagraphId() == null) {
        return null;
      }
      Map<Slot, Execution> note = executions.get(context.getNoteId());
      if (note == null) {
        return null;
      }
      String user = context.isPersonalized() && context.getAuthenticationInfo() != null
          ? context.getAuthenticationInfo().getUser() : null;
      Execution current = note.get(new Slot(context.getParagraphId(), user));
      return current != null && current.owner == this && sessionId.equals(current.sessionId)
          ? current.id : null;
    }

    synchronized void forgetSession(String sessionId) {
      for (Execution execution : active.values()) {
        if (sessionId == null || sessionId.equals(execution.sessionId)) {
          executions.computeIfPresent(execution.noteId, (key, note) -> {
            if (note.remove(execution.slot, execution)) {
              execution.invalidate();
            }
            return note.isEmpty() ? null : note;
          });
        }
      }
    }
  }
}
