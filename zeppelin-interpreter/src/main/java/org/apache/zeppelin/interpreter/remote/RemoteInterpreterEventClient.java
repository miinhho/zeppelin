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

import com.google.gson.Gson;
import org.apache.thrift.TException;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.protocol.TProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.display.AngularObjectRegistryListener;
import org.apache.zeppelin.interpreter.InterpreterResult;
import org.apache.zeppelin.interpreter.InterpreterResultMessage;
import org.apache.zeppelin.interpreter.thrift.ExecutionIdentity;
import org.apache.zeppelin.interpreter.thrift.LibraryMetadata;
import org.apache.zeppelin.interpreter.thrift.OutputAppendEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateAllEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateEvent;
import org.apache.zeppelin.interpreter.thrift.ParagraphInfo;
import org.apache.zeppelin.interpreter.thrift.ProcessIdentity;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterEventService;
import org.apache.zeppelin.interpreter.thrift.RunParagraphsEvent;
import org.apache.zeppelin.interpreter.thrift.WebUrlInfo;
import org.apache.zeppelin.resource.RemoteResource;
import org.apache.zeppelin.resource.Resource;
import org.apache.zeppelin.resource.ResourceId;
import org.apache.zeppelin.resource.ResourcePoolConnector;
import org.apache.zeppelin.resource.ResourceSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * This class is used to communicate with ZeppelinServer via thrift.
 * Contexts and resource pools keep this client across Zeppelin server restarts.
 */
public class RemoteInterpreterEventClient implements ResourcePoolConnector,
    AngularObjectRegistryListener, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterEventClient.class);
  private static final Gson GSON = new Gson();

  // Publish endpoint and identity together; retries must never switch registrations.
  private volatile Attachment attachment;

  private static final class Attachment {
    final PooledRemoteClient<RemoteInterpreterEventService.Client> pool;
    final ProcessIdentity process;

    Attachment(PooledRemoteClient<RemoteInterpreterEventService.Client> pool, ProcessIdentity process) {
      this.pool = pool;
      this.process = process;
    }
  }

  @FunctionalInterface
  private interface Event<R> {
    R send(RemoteInterpreterEventService.Client client, ProcessIdentity process) throws TException;
  }

  public RemoteInterpreterEventClient(String intpEventHost, int intpEventPort, int connectionPoolSize) {
    attachment = new Attachment(createPool(intpEventHost, intpEventPort, connectionPoolSize), null);
  }

  private static PooledRemoteClient<RemoteInterpreterEventService.Client> createPool(
      String intpEventHost, int intpEventPort, int connectionPoolSize) {
    return new PooledRemoteClient<>(() -> {
      TSocket transport = new TSocket(intpEventHost, intpEventPort);
      try {
        transport.open();
      } catch (TTransportException e) {
        throw new IOException(e);
      }
      TProtocol protocol = new TBinaryProtocol(transport);
      return new RemoteInterpreterEventService.Client(protocol);
    }, connectionPoolSize);
  }

  private <R> R send(Event<R> event) {
    Attachment current = attachment;
    if (current.process == null) {
      throw new IllegalStateException("Interpreter process is not registered");
    }
    return current.pool.callRemoteFunction(client -> event.send(client, current.process));
  }

  void bind(ProcessIdentity process) {
    attachment = new Attachment(attachment.pool, process);
  }

  void reconnect(String host, int port, int poolSize, ProcessIdentity process) {
    Attachment previous = attachment;
    attachment = new Attachment(createPool(host, port, poolSize), process);
    previous.pool.close();
  }

  public void registerInterpreterProcess(RegisterInfo registerInfo) {
    attachment.pool.callRemoteFunction(client -> {
      client.registerInterpreterProcess(registerInfo);
      return null;
    });
  }

  public void unRegisterInterpreterProcess(String registrationId) {
    attachment.pool.callRemoteFunction(client -> {
      client.unRegisterInterpreterProcess(registrationId);
      return null;
    });
  }

  public void sendWebUrlInfo(String webUrl) {
    send((client, process) -> {
      client.sendWebUrl(process, new WebUrlInfo(process.getInterpreterGroupId(), webUrl));
      return null;
    });
  }

  /**
   * Get all resources except for specific resourcePool
   *
   * @return
   */
  @Override
  public ResourceSet getAllResources() {
    try {
      List<String> resources = send(RemoteInterpreterEventService.Client::getAllResources);
      ResourceSet resourceSet = new ResourceSet();
      for (String res : resources) {
        RemoteResource resource = RemoteResource.fromJson(res);
        resource.setResourcePoolConnector(this);
        resourceSet.add(resource);
      }
      return resourceSet;
    } catch (Exception e) {
      LOGGER.warn("Fail to getAllResources", e);
      return null;
    }
  }

  public List<ParagraphInfo> getParagraphList(String user, String noteId) {
    return send((client, process) -> client.getParagraphList(process, user, noteId));
  }

  public List<LibraryMetadata> getAllLibraryMetadatas(String interpreter) {
    return attachment.pool.callRemoteFunction(client -> client.getAllLibraryMetadatas(interpreter));
  }

  public ByteBuffer getLibrary(String interpreter, String libraryName) {
    return attachment.pool.callRemoteFunction(client -> client.getLibrary(interpreter, libraryName));
  }

  @Override
  public Object readResource(ResourceId resourceId) {
    try {
      ByteBuffer buffer = send((client, process) -> client.getResource(process, resourceId.toJson()));
      return Resource.deserializeObject(buffer);
    } catch (IOException | ClassNotFoundException e) {
      LOGGER.warn("Fail to readResource: {}", resourceId, e);
      return null;
    }
  }

  /**
   * Invoke method and save result in resourcePool as another resource
   *
   * @param resourceId
   * @param methodName
   * @param paramTypes
   * @param params
   * @return
   */
  @Override
  public Object invokeMethod(
      ResourceId resourceId,
      String methodName,
      Class[] paramTypes,
      Object[] params) {
    LOGGER.debug("Request Invoke method {} of Resource {}", methodName, resourceId.getName());

    InvokeResourceMethodEventMessage invokeMethod = new InvokeResourceMethodEventMessage(
            resourceId,
            methodName,
            paramTypes,
            params,
            null);
    try {
      ByteBuffer buffer = send((client, process) -> client.invokeMethod(process, invokeMethod.toJson()));
      return Resource.deserializeObject(buffer);
    } catch (IOException | ClassNotFoundException e) {
      LOGGER.error("Failed to invoke method", e);
      return null;
    }
  }

  /**
   * Invoke method and save result in resourcePool as another resource
   *
   * @param resourceId
   * @param methodName
   * @param paramTypes
   * @param params
   * @param returnResourceName
   * @return
   */
  @Override
  public Resource invokeMethod(
      ResourceId resourceId,
      String methodName,
      Class[] paramTypes,
      Object[] params,
      String returnResourceName) {
    LOGGER.debug("Request Invoke method {} of Resource {}", methodName, resourceId.getName());

    InvokeResourceMethodEventMessage invokeMethod = new InvokeResourceMethodEventMessage(
            resourceId,
            methodName,
            paramTypes,
            params,
            returnResourceName);

    try {
      ByteBuffer serializedResource =
          send((client, process) -> client.invokeMethod(process, invokeMethod.toJson()));
      Resource deserializedResource = (Resource) Resource.deserializeObject(serializedResource);
      RemoteResource remoteResource = RemoteResource.fromJson(GSON.toJson(deserializedResource));
      remoteResource.setResourcePoolConnector(this);

      return remoteResource;
    } catch (IOException | ClassNotFoundException e) {
      LOGGER.error("Failed to invoke method", e);
      return null;
    }
  }

  public void onInterpreterOutputAppend(
      ExecutionIdentity execution, int outputIndex, String executionOwner, String output) {
    try {
      send((client, process) -> {
        client.appendOutput(process, execution, new OutputAppendEvent(
            execution.getNoteId(), execution.getParagraphId(), outputIndex, output, executionOwner));
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to appendOutput", e);
    }
  }

  public void onInterpreterOutputUpdate(
      ExecutionIdentity execution, int outputIndex, String executionOwner,
      InterpreterResult.Type type, String output) {
    try {
      send((client, process) -> {
        client.updateOutput(process, execution, new OutputUpdateEvent(
            execution.getNoteId(), execution.getParagraphId(), outputIndex, type.name(), output,
            executionOwner));
        return null;
      });

    } catch (Exception e) {
      LOGGER.warn("Fail to updateOutput", e);
    }
  }

  public void onInterpreterOutputUpdateAll(
      ExecutionIdentity execution, String executionOwner, List<InterpreterResultMessage> messages) {
    try {
      send((client, process) -> {
        client.updateAllOutput(process, execution, new OutputUpdateAllEvent(
            execution.getNoteId(), execution.getParagraphId(), convertToThrift(messages), executionOwner));
        return null;
      });

    } catch (Exception e) {
      LOGGER.warn("Fail to updateAllOutput", e);
    }
  }

  private List<org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage>
        convertToThrift(List<InterpreterResultMessage> messages) {
    List<org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage> thriftMessages =
        new ArrayList<>();
    for (InterpreterResultMessage message : messages) {
      thriftMessages.add(
          new org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage(
              message.getType().name(), message.getData()));
    }
    return thriftMessages;
  }

  public void runParagraphs(ExecutionIdentity execution, String noteId,
                            List<String> paragraphIds, List<Integer> paragraphIndices) {
    RunParagraphsEvent event =
        new RunParagraphsEvent(noteId, paragraphIds, paragraphIndices, execution.getParagraphId());
    try {
      send((client, process) -> {
        client.runParagraphs(process, execution, event);
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to runParagraphs: {}", event, e);
    }
  }

  public void checkpointOutput(ExecutionIdentity execution) {
    try {
      send((client, process) -> {
        client.checkpointOutput(process, execution);
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to checkpointOutput for {}", execution, e);
    }
  }

  public void onParaInfosReceived(ExecutionIdentity execution, Map<String, String> infos) {
    try {
      send((client, process) -> {
        client.sendParagraphInfo(process, execution, GSON.toJson(infos));
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to onParaInfosReceived: {}", infos, e);
    }
  }

  @Override
  public synchronized void onAddAngularObject(String interpreterGroupId, AngularObject angularObject) {
    try {
      send((client, process) -> {
        client.addAngularObject(process, angularObject.toJson());
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to add AngularObject: {}", angularObject, e);
    }
  }

  @Override
  public void onUpdateAngularObject(String interpreterGroupId, AngularObject angularObject) {
    try {
      send((client, process) -> {
        client.updateAngularObject(process, angularObject.toJson());
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to update AngularObject: {}", angularObject, e);
    }
  }

  @Override
  public void onRemoveAngularObject(String interpreterGroupId, AngularObject angularObject) {
    try {
      send((client, process) -> {
        client.removeAngularObject(process,
                angularObject.getNoteId(),
                angularObject.getParagraphId(),
                angularObject.getName());
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to remove AngularObject", e);
    }
  }

  public void updateParagraphConfig(ExecutionIdentity execution, Map<String, String> config) {
    try {
      send((client, process) -> {
        client.updateParagraphConfig(process, execution, config);
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to updateParagraphConfig", e);
    }
  }

  @Override
  public void close() {
    attachment.pool.close();
  }
}
