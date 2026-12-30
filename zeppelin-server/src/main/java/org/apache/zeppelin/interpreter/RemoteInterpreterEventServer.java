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

import static org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars
    .ZEPPELIN_INTERPRETER_OUTPUT_EVENTS_PER_BATCH;
import static org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars
    .ZEPPELIN_INTERPRETER_OUTPUT_WORKER_COUNT;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.apache.commons.io.FileUtils;
import org.apache.thrift.TException;
import org.apache.thrift.server.TThreadPoolServer;
import org.apache.thrift.transport.TServerSocket;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.interpreter.InterpreterProcessRegistry.Execution;
import org.apache.zeppelin.interpreter.remote.AppendOutputRunner;
import org.apache.zeppelin.interpreter.remote.InvokeResourceMethodEventMessage;
import org.apache.zeppelin.interpreter.remote.ParagraphOutputDispatcher;
import org.apache.zeppelin.interpreter.remote.RemoteAngularObject;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcessListener;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterUtils;
import org.apache.zeppelin.interpreter.thrift.ExecutionIdentity;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.LibraryMetadata;
import org.apache.zeppelin.interpreter.thrift.ParagraphInfo;
import org.apache.zeppelin.interpreter.thrift.ProcessIdentity;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.OutputAppendEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateAllEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateEvent;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterEventService;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage;
import org.apache.zeppelin.interpreter.thrift.RunParagraphsEvent;
import org.apache.zeppelin.interpreter.thrift.WebUrlInfo;
import org.apache.zeppelin.resource.RemoteResource;
import org.apache.zeppelin.resource.Resource;
import org.apache.zeppelin.resource.ResourceId;
import org.apache.zeppelin.resource.ResourcePool;
import org.apache.zeppelin.resource.ResourceSet;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public class RemoteInterpreterEventServer implements RemoteInterpreterEventService.Iface {

  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterEventServer.class);
  private static final Gson GSON = new Gson();

  private int port;
  private String host;
  private ZeppelinConfiguration zConf;
  private TThreadPoolServer thriftServer;
  private InterpreterSettingManager interpreterSettingManager;

  private final ScheduledExecutorService appendService =
      Executors.newSingleThreadScheduledExecutor();
  private ScheduledFuture<?> appendFuture;
  private final ParagraphOutputDispatcher outputDispatcher;
  private final RemoteInterpreterProcessListener listener;
  private final InterpreterProcessRegistry processRegistry = new InterpreterProcessRegistry();

  public InterpreterProcessRegistry getProcessRegistry() {
    return processRegistry;
  }

  public RemoteInterpreterEventServer(ZeppelinConfiguration zConf,
                                      InterpreterSettingManager interpreterSettingManager) {
    this.zConf = zConf;
    this.interpreterSettingManager = interpreterSettingManager;
    this.listener = interpreterSettingManager.getRemoteInterpreterProcessListener();
    this.outputDispatcher = new ParagraphOutputDispatcher(listener,
        zConf.getInt(ZEPPELIN_INTERPRETER_OUTPUT_WORKER_COUNT),
        zConf.getInt(ZEPPELIN_INTERPRETER_OUTPUT_EVENTS_PER_BATCH));
  }

  public void start() throws IOException {
    Thread startingThread = new Thread() {
      @Override
      public void run() {
        try (TServerSocket tSocket = new TServerSocket(zConf.getZeppelinServerRpcPort().orElse(
            RemoteInterpreterUtils.findAvailablePort(zConf.getZeppelinServerRPCPortRange())))
        ) {
          port = tSocket.getServerSocket().getLocalPort();
          host = RemoteInterpreterUtils.findAvailableHostAddress();
          LOGGER.info("InterpreterEventServer is starting at {}:{}", host, port);
          RemoteInterpreterEventService.Processor<RemoteInterpreterEventServer> processor =
              new RemoteInterpreterEventService.Processor<>(RemoteInterpreterEventServer.this);
          thriftServer = new TThreadPoolServer(
              new TThreadPoolServer.Args(tSocket).processor(processor));
          thriftServer.serve();
        } catch (IOException | TTransportException e ) {
          throw new RuntimeException("Fail to create TServerSocket", e);
        }
        LOGGER.info("ThriftServer-Thread finished");
      }
    };
    startingThread.start();
    long start = System.currentTimeMillis();
    while ((System.currentTimeMillis() - start) < 30 * 1000) {
      if (thriftServer != null && thriftServer.isServing()) {
        break;
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
    }

    if (thriftServer != null && !thriftServer.isServing()) {
      throw new IOException("Fail to start InterpreterEventServer in 30 seconds.");
    }
    LOGGER.info("RemoteInterpreterEventServer is started");

    appendFuture = appendService.scheduleWithFixedDelay(
        outputDispatcher::flush, 0, AppendOutputRunner.BUFFER_TIME_MS, TimeUnit.MILLISECONDS);
  }

  public void stop() {
    if (thriftServer != null) {
      thriftServer.stop();
    }
    if (appendFuture != null) {
      appendFuture.cancel(true);
    }
    appendService.shutdownNow();
    outputDispatcher.close();
    LOGGER.info("RemoteInterpreterEventServer is stopped");
  }


  public int getPort() {
    return port;
  }

  public String getHost() {
    return host;
  }

  @Override
  public void registerInterpreterProcess(RegisterInfo registerInfo) throws InterpreterRPCException, TException {
    processRegistry.register(registerInfo);
  }

  @Override
  public void unRegisterInterpreterProcess(String registrationId) {
    processRegistry.unregister(registrationId);
  }

  @Override
  public void sendWebUrl(ProcessIdentity process, WebUrlInfo weburlInfo)
      throws InterpreterRPCException {
    ManagedInterpreterGroup group = getProcessRegistry().require(process);
    if (!group.getId().equals(weburlInfo.getInterpreterGroupId())) {
      throw new InterpreterRPCException("Web URL belongs to a different interpreter group");
    }
    group.setWebUrl(weburlInfo.getWeburl());
  }

  private static void requireTarget(ExecutionIdentity execution, String noteId, String paragraphId)
      throws InterpreterRPCException {
    if (!execution.getNoteId().equals(noteId) || !execution.getParagraphId().equals(paragraphId)) {
      throw new InterpreterRPCException("Mismatched paragraph event target");
    }
  }

  private Execution requireOutput(ProcessIdentity process, ExecutionIdentity identity,
                                  String noteId, String paragraphId, String owner)
      throws InterpreterRPCException {
    Execution execution = getProcessRegistry().requireExecution(process, identity);
    requireTarget(identity, noteId, paragraphId);
    if (!Objects.equals(execution.getExecutionOwner(), owner)) {
      throw new InterpreterRPCException("Mismatched output owner");
    }
    return execution;
  }

  @Override
  public void appendOutput(ProcessIdentity process, ExecutionIdentity identity,
                           OutputAppendEvent event) throws InterpreterRPCException {
    Execution execution = requireOutput(process, identity, event.getNoteId(),
        event.getParagraphId(), event.getExecutionOwner());
    try {
      outputDispatcher.appendOutput(execution, event.getIndex(), event.getData());
    } catch (IllegalStateException e) {
      throw new InterpreterRPCException(e.toString());
    }
  }

  @Override
  public void updateOutput(ProcessIdentity process, ExecutionIdentity identity,
                           OutputUpdateEvent event) throws InterpreterRPCException {
    Execution execution = requireOutput(process, identity, event.getNoteId(),
        event.getParagraphId(), event.getExecutionOwner());
    // Complete replacements before the interpreter can publish its terminal result.
    awaitOutput(execution.getNoteId(), () -> outputDispatcher.updateOutput(
        execution, event.getIndex(), InterpreterResult.Type.valueOf(event.getType()), event.getData()));
  }

  @Override
  public void updateAllOutput(ProcessIdentity process, ExecutionIdentity identity,
                              OutputUpdateAllEvent event) throws InterpreterRPCException {
    Execution execution = requireOutput(process, identity, event.getNoteId(),
        event.getParagraphId(), event.getExecutionOwner());
    List<InterpreterResultMessage> messages = new ArrayList<>(event.getMsgSize());
    for (RemoteInterpreterResultMessage message : event.getMsg()) {
      messages.add(new InterpreterResultMessage(
          InterpreterResult.Type.valueOf(message.getType()), message.getData()));
    }
    awaitOutput(execution.getNoteId(), () -> outputDispatcher.updateAllOutput(execution, messages));
  }

  @Override
  public void checkpointOutput(ProcessIdentity process, ExecutionIdentity identity)
      throws InterpreterRPCException {
    Execution execution = getProcessRegistry().requireExecution(process, identity);
    awaitOutput(execution.getNoteId(), () -> outputDispatcher.checkpointOutput(execution));
  }

  private void awaitOutput(String noteId, Supplier<Future<Void>> submission)
      throws InterpreterRPCException {
    try {
      submission.get().get();
    } catch (InterruptedException e) {
      // Interrupting this RPC wait does not cancel output already accepted by the dispatcher.
      Thread.currentThread().interrupt();
      throw new InterpreterRPCException("Interrupted while waiting for output: " + noteId);
    } catch (ExecutionException e) {
      throw new InterpreterRPCException("Failed to process output for note " + noteId
          + ": " + e.getCause());
    } catch (IllegalStateException e) {
      throw new InterpreterRPCException(e.toString());
    }
  }

  @Override
  public void runParagraphs(ProcessIdentity process, ExecutionIdentity execution,
                            RunParagraphsEvent event) throws InterpreterRPCException {
    getProcessRegistry().require(process, execution);
    // ZeppelinContext.run can target a different note, but cannot change its caller.
    if (!execution.getParagraphId().equals(event.getCurParagraphId())) {
      throw new InterpreterRPCException("Mismatched calling paragraph");
    }
    try {
      listener.runParagraphs(event.getNoteId(), event.getParagraphIndices(),
          event.getParagraphIds(), event.getCurParagraphId());
      if (InterpreterContext.get() != null) {
        LOGGER.info("complete runParagraphs.{} {}", InterpreterContext.get().getParagraphId(), event);
      } else {
        LOGGER.info("complete runParagraphs.{}", event);
      }
    } catch (IOException e) {
      throw new InterpreterRPCException(e.toString());
    }
  }

  @Override
  public void addAngularObject(ProcessIdentity process, String json) throws InterpreterRPCException {
    ManagedInterpreterGroup interpreterGroup = getProcessRegistry().require(process);
    AngularObject<?> angularObject = AngularObject.fromJson(json);
    interpreterGroup.getAngularObjectRegistry().add(angularObject.getName(),
        angularObject.get(), angularObject.getNoteId(), angularObject.getParagraphId());

    if (angularObject.getNoteId() != null) {
      try {
        interpreterSettingManager.getNotebook().processNote(angularObject.getNoteId(),
          note -> {
            if (note != null) {
              note.addOrUpdateAngularObject(interpreterGroup.getId(), angularObject);
              interpreterSettingManager.getNotebook().saveNote(note, AuthenticationInfo.ANONYMOUS);
            }
            return null;
          });
      } catch (IOException e) {
        LOGGER.error("Fail to get note: {}", angularObject.getNoteId());
      }
    }
  }

  @Override
  public void updateAngularObject(ProcessIdentity process, String json)
      throws InterpreterRPCException {
    ManagedInterpreterGroup interpreterGroup = getProcessRegistry().require(process);
    AngularObject<?> angularObject = AngularObject.fromJson(json);
    AngularObject localAngularObject = interpreterGroup.getAngularObjectRegistry().get(
        angularObject.getName(), angularObject.getNoteId(), angularObject.getParagraphId());
    if (localAngularObject instanceof RemoteAngularObject) {
      // to avoid ping-pong loop
      ((RemoteAngularObject) localAngularObject).set(
          angularObject.get(), true, false);
    } else {
      localAngularObject.set(angularObject.get());
    }

    if (angularObject.getNoteId() != null) {
      try {
        interpreterSettingManager.getNotebook().processNote(angularObject.getNoteId(),
            note -> {
              if (note != null) {
                note.addOrUpdateAngularObject(interpreterGroup.getId(), angularObject);
                interpreterSettingManager.getNotebook().saveNote(note, AuthenticationInfo.ANONYMOUS);
              }
              return null;
            });
      } catch (IOException e) {
        LOGGER.error("Fail to get note: {}", angularObject.getNoteId());
      }
    }
  }

  @Override
  public void removeAngularObject(ProcessIdentity process, String noteId,
                                  String paragraphId, String name) throws InterpreterRPCException {
    ManagedInterpreterGroup interpreterGroup = getProcessRegistry().require(process);
    interpreterGroup.getAngularObjectRegistry().remove(name, noteId, paragraphId);

    if (noteId != null) {
      try {
        interpreterSettingManager.getNotebook().processNote(noteId,
          note -> {
            if (note == null) {
              throw new IOException("Fail to get note: " + noteId);
            }
            note.deleteAngularObject(interpreterGroup.getId(), noteId, paragraphId, name);
            return null;
          });
      } catch (IOException e) {
        LOGGER.warn("Fail to removeAngularObject of note: {}", noteId, e);
      }
    }
  }

  @Override
  public void sendParagraphInfo(ProcessIdentity process, ExecutionIdentity execution, String json)
      throws InterpreterRPCException {
    ManagedInterpreterGroup interpreterGroup = getProcessRegistry().require(process, execution);
    Map<String, String> paraInfos = GSON.fromJson(json,
        new TypeToken<Map<String, String>>() {
        }.getType());
    String noteId = paraInfos.get("noteId");
    String paraId = paraInfos.get("paraId");
    requireTarget(execution, noteId, paraId);
    String settingId = interpreterGroup.getInterpreterSetting().getId();
    if (settingId != null) {
      listener.onParaInfosReceived(noteId, paraId, settingId, paraInfos);
    }
  }

  @Override
  public List<String> getAllResources(ProcessIdentity process) throws InterpreterRPCException {
    ManagedInterpreterGroup source = getProcessRegistry().require(process);
    ResourceSet resourceSet = getAllResourcePoolExcept(source.getId());
    List<String> resourceList = new LinkedList<>();
    for (Resource r : resourceSet) {
      resourceList.add(r.toJson());
    }
    return resourceList;
  }

  @Override
  public ByteBuffer getResource(ProcessIdentity process, String resourceIdJson)
      throws InterpreterRPCException {
    ManagedInterpreterGroup source = getProcessRegistry().require(process);
    ResourceId resourceId = ResourceId.fromJson(resourceIdJson);
    Object o = getResource(resourceGroup(source, resourceId), resourceId);
    ByteBuffer obj;
    if (o == null) {
      obj = ByteBuffer.allocate(0);
    } else {
      try {
        obj = Resource.serializeObject(o);
      } catch (IOException e) {
        throw new InterpreterRPCException(e.toString());
      }
    }
    return obj;
  }

  @Override
  public ByteBuffer invokeMethod(ProcessIdentity process, String invokeMethodJson)
      throws InterpreterRPCException {
    ManagedInterpreterGroup source = getProcessRegistry().require(process);
    InvokeResourceMethodEventMessage invokeMethodMessage =
        InvokeResourceMethodEventMessage.fromJson(invokeMethodJson);
    Object ret = invokeResourceMethod(resourceGroup(source, invokeMethodMessage.resourceId),
        invokeMethodMessage);
    ByteBuffer obj = null;
    if (ret == null) {
      obj = ByteBuffer.allocate(0);
    } else {
      try {
        obj = Resource.serializeObject(ret);
      } catch (IOException e) {
        LOGGER.error("invokeMethod failed", e);
        throw new InterpreterRPCException(e.toString());
      }
    }
    return obj;
  }

  @Override
  public List<ParagraphInfo> getParagraphList(ProcessIdentity process, String user, String noteId)
      throws InterpreterRPCException, TException {
    getProcessRegistry().require(process);
    LOGGER.info("get paragraph list from remote interpreter noteId: {}, user = {}",noteId, user);

    if (user != null && noteId != null) {
      List<ParagraphInfo> paragraphInfos = null;
      try {
        paragraphInfos = listener.getParagraphList(user, noteId);
      } catch (IOException e) {
       throw new InterpreterRPCException(e.toString());
      }
      return paragraphInfos;
    } else {
      LOGGER.error("user or noteId is null!");
      return Collections.emptyList();
    }
  }

  private ManagedInterpreterGroup resourceGroup(ManagedInterpreterGroup source, ResourceId resource) {
    // Distributed resources can belong to another group. Never resolve the caller by logical ID.
    String poolId = resource.getResourcePoolId();
    return source.getId().equals(poolId)
        ? source : interpreterSettingManager.getInterpreterGroupById(poolId);
  }

  private Object invokeResourceMethod(ManagedInterpreterGroup intpGroup,
                                      final InvokeResourceMethodEventMessage message) {
    final ResourceId resourceId = message.resourceId;
    if (intpGroup == null) {
      return null;
    }

    RemoteInterpreterProcess remoteInterpreterProcess = intpGroup.getRemoteInterpreterProcess();
    if (remoteInterpreterProcess == null) {
      ResourcePool localPool = intpGroup.getResourcePool();
      if (localPool != null) {
        Resource res = localPool.get(resourceId.getName());
        if (res != null) {
          try {
            return res.invokeMethod(
                message.methodName,
                message.getParamTypes(),
                message.params,
                message.returnResourceName);
          } catch (Exception e) {
            LOGGER.error(e.getMessage(), e);
            return null;
          }
        } else {
          // object is null. can't invoke any method
          LOGGER.error("Can't invoke method {} on null object", message.methodName);
          return null;
        }
      } else {
        LOGGER.error("no resource pool");
        return null;
      }
    } else if (remoteInterpreterProcess.isRunning()) {
      ByteBuffer res = remoteInterpreterProcess.callRemoteFunction(client ->
              client.resourceInvokeMethod(
                  resourceId.getNoteId(),
                  resourceId.getParagraphId(),
                  resourceId.getName(),
                  message.toJson()));

      try {
        return Resource.deserializeObject(res);
      } catch (Exception e) {
        LOGGER.error(e.getMessage(), e);
      }
      return null;
    }
    return null;
  }

  private Object getResource(ManagedInterpreterGroup intpGroup, ResourceId resourceId) {
    if (intpGroup == null) {
      return null;
    }
    RemoteInterpreterProcess remoteInterpreterProcess = intpGroup.getRemoteInterpreterProcess();
    ByteBuffer buffer = remoteInterpreterProcess.callRemoteFunction(client ->
            client.resourceGet(
                resourceId.getNoteId(),
                resourceId.getParagraphId(),
                resourceId.getName()));

    try {
      return Resource.deserializeObject(buffer);
    } catch (Exception e) {
      LOGGER.error(e.getMessage(), e);
    }
    return null;
  }

  private ResourceSet getAllResourcePoolExcept(String interpreterGroupId) {
    ResourceSet resourceSet = new ResourceSet();
    for (ManagedInterpreterGroup intpGroup : interpreterSettingManager.getAllInterpreterGroup()) {
      if (intpGroup.getId().equals(interpreterGroupId)) {
        continue;
      }

      RemoteInterpreterProcess remoteInterpreterProcess = intpGroup.getRemoteInterpreterProcess();
      if (remoteInterpreterProcess == null) {
        ResourcePool localPool = intpGroup.getResourcePool();
        if (localPool != null) {
          resourceSet.addAll(localPool.getAll());
        }
      } else if (remoteInterpreterProcess.isRunning()) {
        List<String> resourceList = remoteInterpreterProcess.callRemoteFunction(
                client -> client.resourcePoolGetAll());
        for (String res : resourceList) {
          resourceSet.add(RemoteResource.fromJson(res));
        }
      }
    }
    return resourceSet;
  }

  @Override
  public void updateParagraphConfig(ProcessIdentity process, ExecutionIdentity execution,
                                    Map<String, String> config) throws InterpreterRPCException {
    getProcessRegistry().require(process, execution);
    String noteId = execution.getNoteId();
    String paragraphId = execution.getParagraphId();
    try {
      LOGGER.info("Update paragraph config");
      interpreterSettingManager.getNotebook().processNote(noteId,
          note -> {
            note.getParagraph(paragraphId).updateConfig(config);
            interpreterSettingManager.getNotebook().saveNote(note, AuthenticationInfo.ANONYMOUS);
            return null;
          });
    } catch (Exception e) {
      LOGGER.error("Fail to updateParagraphConfig", e);
    }

  }

  // Bootstrap library downloads precede process registration.
  @Override
  public List<LibraryMetadata> getAllLibraryMetadatas(String interpreter) throws TException {
    Optional<Path> interpreterLocalRepo = resolveInterpreterRepository(interpreter);
    if (interpreterLocalRepo.isEmpty()) {
      LOGGER.warn("Unable to resolve local repository for requested interpreter");
      return Collections.emptyList();
    }

    Path repository = interpreterLocalRepo.get();
    List<LibraryMetadata> metaDatas = new ArrayList<>();
    try (DirectoryStream<Path> libraries =
             Files.newDirectoryStream(repository, "*.jar")) {
      for (Path entry : libraries) {
        Optional<Path> library = resolveLibrary(repository, entry.getFileName().toString());
        if (library.isEmpty()) {
          continue;
        }

        Path libraryPath = library.get();
        try {
          metaDatas.add(new LibraryMetadata(
              libraryPath.getFileName().toString(),
              FileUtils.checksumCRC32(libraryPath.toFile())));
        } catch (IOException e) {
          LOGGER.warn("Unable to calculate interpreter library checksum", e);
        }
      }
    } catch (IOException e) {
      LOGGER.warn("Unable to list libraries for requested interpreter", e);
    }
    return metaDatas;
  }


  @Override
  public ByteBuffer getLibrary(String interpreter, String libraryName) throws TException {
    Optional<Path> library = resolveInterpreterRepository(interpreter)
        .flatMap(repository -> resolveLibrary(repository, libraryName));
    if (library.isEmpty()) {
      LOGGER.warn("Unable to resolve requested interpreter library");
      return null;
    }

    try {
      return ByteBuffer.wrap(Files.readAllBytes(library.get()));
    } catch (IOException e) {
      LOGGER.error("Unable to read requested interpreter library", e);
    }
    return null;
  }

  private Optional<Path> resolveInterpreterRepository(String interpreter) {
    if (interpreter == null || interpreter.isBlank()) {
      return Optional.empty();
    }

    try {
      InterpreterSetting interpreterSetting =
          interpreterSettingManager.getInterpreterSettingByName(interpreter);
      if (interpreterSetting == null || interpreterSetting.getId() == null) {
        return Optional.empty();
      }

      Path repositoryName = Path.of(interpreterSetting.getId());
      if (repositoryName.isAbsolute() || repositoryName.getNameCount() != 1) {
        return Optional.empty();
      }

      Path repositoryRoot = Path.of(
          zConf.getAbsoluteDir(ZeppelinConfiguration.ConfVars.ZEPPELIN_DEP_LOCALREPO))
          .toRealPath();
      Path interpreterRepository = repositoryRoot.resolve(repositoryName).normalize();
      if (!repositoryRoot.equals(interpreterRepository.getParent())
          || !Files.isDirectory(interpreterRepository, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }

      Path realInterpreterRepository = interpreterRepository.toRealPath();
      if (!repositoryRoot.equals(realInterpreterRepository.getParent())) {
        return Optional.empty();
      }
      return Optional.of(realInterpreterRepository);
    } catch (IOException | InvalidPathException e) {
      LOGGER.debug("Unable to resolve interpreter repository", e);
      return Optional.empty();
    }
  }

  private Optional<Path> resolveLibrary(Path interpreterRepository, String libraryName) {
    if (libraryName == null || !libraryName.endsWith(".jar")) {
      return Optional.empty();
    }

    try {
      Path libraryPath = Path.of(libraryName);
      if (libraryPath.isAbsolute() || libraryPath.getNameCount() != 1) {
        return Optional.empty();
      }

      Path library = interpreterRepository.resolve(libraryPath).normalize();
      if (!interpreterRepository.equals(library.getParent())
          || !Files.isRegularFile(library, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }

      Path realLibrary = library.toRealPath();
      if (!interpreterRepository.equals(realLibrary.getParent())) {
        return Optional.empty();
      }
      return Optional.of(realLibrary);
    } catch (IOException | InvalidPathException e) {
      LOGGER.debug("Unable to resolve interpreter library", e);
      return Optional.empty();
    }
  }

}
