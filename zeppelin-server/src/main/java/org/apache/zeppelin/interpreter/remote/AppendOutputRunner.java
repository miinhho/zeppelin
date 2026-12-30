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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.zeppelin.interpreter.InterpreterProcessRegistry.Execution;
import java.util.function.BooleanSupplier;

/**
 * Synchronously delivers an append batch, merging events for each paragraph output.
 */
public class AppendOutputRunner {
  private static final Logger LOGGER = LoggerFactory.getLogger(AppendOutputRunner.class);
  public static final Long BUFFER_TIME_MS = Long.valueOf(100);
  private static final Long SAFE_PROCESSING_TIME = Long.valueOf(10);
  private static final Long SAFE_PROCESSING_STRING_SIZE = Long.valueOf(100000);

  private final RemoteInterpreterProcessListener listener;

  public AppendOutputRunner(RemoteInterpreterProcessListener listener) {
    this.listener = listener;
  }

  public void run(List<AppendOutputBuffer> batch) {
    run(batch, () -> true);
  }

  /** Stops between append groups when delivery is disallowed; an active callback may finish. */
  void run(List<AppendOutputBuffer> batch, BooleanSupplier mayDeliver) {
    if (batch.isEmpty()) {
      return;
    }
    long start = System.currentTimeMillis();
    long size = 0;
    Map<ParagraphOutputKey, StringBuilder> groups = new LinkedHashMap<>();
    ParagraphOutputKey currentKey = null;
    StringBuilder currentData = null;
    for (AppendOutputBuffer append : batch) {
      if (currentKey == null || !currentKey.matches(append)) {
        currentKey = new ParagraphOutputKey(append);
        currentData = groups.computeIfAbsent(currentKey, key -> new StringBuilder());
      }
      currentData.append(append.getData());
    }
    for (Map.Entry<ParagraphOutputKey, StringBuilder> group : groups.entrySet()) {
      if (!mayDeliver.getAsBoolean()) {
        return;
      }
      size += flush(group.getKey(), group.getValue());
    }
    long time = System.currentTimeMillis() - start;
    if (time > SAFE_PROCESSING_TIME) {
      LOGGER.warn("Processing time for buffered append-output is high: {} milliseconds.", time);
    } else {
      LOGGER.debug("Processing time for append-output took {} milliseconds", time);
    }
    if (size > SAFE_PROCESSING_STRING_SIZE) {
      LOGGER.warn("Processing size for buffered append-output is high: {} characters.", size);
    } else {
      LOGGER.debug("Processing size for append-output is {} characters", size);
    }
  }

  private long flush(ParagraphOutputKey key, StringBuilder data) {
    long size = data.length();
    Execution execution = key.execution;
    try {
      execution.requireCurrent();
      listener.onParagraphOutputAppend(execution.getNoteId(), execution.getParagraphId(),
          key.index, execution.getExecutionOwner(), data.toString());
    } catch (RuntimeException e) {
      // A stale paragraph must not abort delivery of later output in this drain.
      LOGGER.warn("Failed to append output for note {} paragraph {}",
          execution.getNoteId(), execution.getParagraphId(), e);
    } finally {
      // A callback's interrupt must not leak to the next callback or stop the output worker.
      Thread.interrupted();
    }
    data.setLength(0);
    return size;
  }

  private static final class ParagraphOutputKey {
    private final Execution execution;
    private final int index;

    private ParagraphOutputKey(AppendOutputBuffer append) {
      execution = append.getExecution();
      index = append.getIndex();
    }

    private boolean matches(AppendOutputBuffer append) {
      return execution == append.getExecution() && index == append.getIndex();
    }

    @Override
    public boolean equals(Object other) {
      if (!(other instanceof ParagraphOutputKey)) {
        return false;
      }
      ParagraphOutputKey key = (ParagraphOutputKey) other;
      return execution == key.execution && index == key.index;
    }

    @Override
    public int hashCode() {
      return 31 * System.identityHashCode(execution) + index;
    }
  }
}
