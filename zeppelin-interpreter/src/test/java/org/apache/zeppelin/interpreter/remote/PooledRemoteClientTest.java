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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TMemoryBuffer;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService.Client;
import org.junit.jupiter.api.Test;

class PooledRemoteClientTest {
  @Test
  void lostReplyDoesNotReplayUserWorkButReadOnlyCallsCanRetry() {
    AtomicInteger writes = new AtomicInteger();
    AtomicInteger reads = new AtomicInteger();
    try (var pool = new PooledRemoteClient<>(() -> new Client(new TBinaryProtocol(new TMemoryBuffer(64))))) {
      assertThrows(RuntimeException.class, () -> pool.callOnce(client -> {
        writes.incrementAndGet();
        throw new TTransportException("reply lost");
      }));
      assertEquals(1, writes.get());
      String result = pool.callRemoteFunction(client -> {
        if (reads.incrementAndGet() == 1) {
          throw new TTransportException("connection reset");
        }
        return "ok";
      });
      assertEquals("ok", result);
    }
  }
}
