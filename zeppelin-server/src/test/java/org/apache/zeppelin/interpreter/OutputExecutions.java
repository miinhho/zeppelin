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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.zeppelin.interpreter.InterpreterProcessRegistry.Execution;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterRunningProcess;
import org.apache.zeppelin.interpreter.thrift.ExecutionIdentity;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.ProcessIdentity;

/** Real process and execution lifetimes for event-server and output-queue tests. */
public final class OutputExecutions {
  private final InterpreterProcessRegistry registry;
  private final Map<List<String>, ExecutionIdentity> identities = new ConcurrentHashMap<>();
  final ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
  final InterpreterProcessRegistry.Attachment attachment;
  final ProcessIdentity process;

  public OutputExecutions() {
    this(new InterpreterProcessRegistry());
  }

  OutputExecutions(InterpreterProcessRegistry registry) {
    this.registry = registry;
    when(group.getId()).thenReturn("group");
    RemoteInterpreterRunningProcess remote = new RemoteInterpreterRunningProcess(
        "test", group.getId(), 1000, 1, "localhost", 0, "localhost", 0, false);
    process = new ProcessIdentity(group.getId(), remote.getRegistrationId());
    attachment = registry.starting(group, remote);
    attachment.running();
  }

  ExecutionIdentity begin(String note, String paragraph, String owner) {
    ExecutionIdentity identity = attachment.beginExecution("session", note, paragraph, owner);
    identities.put(List.of(note, paragraph), identity);
    return identity;
  }

  ExecutionIdentity identity(String note, String paragraph) {
    return identities.computeIfAbsent(List.of(note, paragraph),
        key -> attachment.beginExecution("session", note, paragraph, null));
  }

  public Execution get(String note, String paragraph) {
    try {
      return registry.requireExecution(process, identity(note, paragraph));
    } catch (InterpreterRPCException e) {
      throw new AssertionError(e);
    }
  }

  public Execution start(String note, String paragraph, String owner) {
    begin(note, paragraph, owner);
    return get(note, paragraph);
  }
}
