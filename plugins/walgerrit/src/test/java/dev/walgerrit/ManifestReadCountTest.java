// Copyright 2026 The WalGerrit Authors
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package dev.walgerrit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gerrit.entities.Project;
import dev.walgerrit.proto.StorageProto.IndexCursor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import com.google.gerrit.server.config.GerritRuntime;
import org.eclipse.jgit.errors.RepositoryNotFoundException;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pins the object-store round-trip budget of common Gerrit operations. In {@code s3} mode every
 * counted operation is one network round trip, so these bounds are the performance contract.
 */
class ManifestReadCountTest {
  private static final int COMMITS = 200;
  private static final String CATALOG_READ = "GET-if-changed catalog/manifest.pb";

  @TempDir Path root;

  @Test
  void handlesRevalidateOnceAndServeLookupsFromMemory() throws Exception {
    CountingObjectStore store = new CountingObjectStore(new FileObjectStore(root.resolve("bucket")));
    WalGitRepositoryManager manager = manager(store, "0");
    Project.NameKey project = Project.nameKey("platform/budget");
    manager.createRepository(project).close();
    store.reset();

    ObjectId tip;
    try (Repository repository = manager.openRepository(project)) {
      assertEquals(1, store.repositoryManifestReads(), "opening a handle revalidates exactly once");
      assertEquals(
          1,
          store.count("GET-if-changed catalog/manifest.pb"),
          "and resolves the name with one conditional catalog read");
      store.reset();

      tip = insertChain(repository, COMMITS);
      assertEquals(
          0,
          store.repositoryManifestReads(),
          "object insertion consults JGit's in-memory pack list, not the object store");
      assertEquals(
          0,
          store.count("CAS manifest.pb"),
          "a flush uploads its pack but publishes nothing; the ref transaction carries it");
      store.reset();

      RefUpdate update = repository.updateRef(Constants.R_HEADS + "main");
      update.setNewObjectId(tip);
      assertEquals(RefUpdate.Result.NEW, update.update());
      assertEquals(
          1,
          store.repositoryManifestReads(),
          "a ref transaction revalidates once before validating expected values");
      assertEquals(1, store.count("CAS manifest.pb"));
      store.reset();

      assertEquals(tip, repository.exactRef(Constants.R_HEADS + "main").getObjectId());
      repository.getRefDatabase().getRefs();
      assertEquals(COMMITS, walk(repository, tip));
      assertEquals(0, store.repositoryManifestReads(), "reads on an open handle never touch the store");
    }

    store.reset();
    try (Repository fresh = manager.openRepository(project)) {
      assertTrue(fresh.exactRef(Constants.HEAD).isSymbolic());
      assertEquals(tip, fresh.exactRef(Constants.R_HEADS + "main").getObjectId());
      try (RevWalk walk = new RevWalk(fresh)) {
        RevCommit commit = walk.parseCommit(tip);
        assertTrue(fresh.open(commit.getTree()).getBytes().length > 0);
      }
      assertEquals(1, store.repositoryManifestReads(), "a new handle costs exactly one conditional read");
      assertEquals(0, store.writes());
    }
  }

  @Test
  void noteDbStyleWriteCyclesCostOneConditionalReadEach() throws Exception {
    CountingObjectStore store = new CountingObjectStore(new FileObjectStore(root.resolve("bucket")));
    WalGitRepositoryManager manager = manager(store, "0");
    Project.NameKey project = Project.nameKey("platform/cycles");
    manager.createRepository(project).close();

    int cycles = 20;
    try (Repository repository = manager.openRepository(project)) {
      store.reset();
      for (int i = 0; i < cycles; i++) {
        ObjectId commit = WalGitRepositoryManagerTest.insertCommit(repository, "meta " + i);
        RefUpdate update = repository.updateRef("refs/changes/01/" + (100 + i) + "/meta");
        update.setNewObjectId(commit);
        assertEquals(RefUpdate.Result.NEW, update.update());
      }
    }
    assertEquals(cycles, store.repositoryManifestReads(), "one conditional read per ref transaction");
    assertEquals(cycles, store.count("CAS manifest.pb"), "one CAS per cycle: the reftable carries the pack");
  }

  @Test
  void sweepListsManifestsOnceAndReadsOnlyThoseThatChanged() throws Exception {
    Path bucket = root.resolve("bucket");
    CountingObjectStore store = new CountingObjectStore(new FileObjectStore(bucket));
    WalGitRepositoryManager nodeA = manager(store, "0");
    WalGitRepositoryManager nodeB =
        new WalGitRepositoryManager(
            WalGitConfiguration.from(new Config(), root.resolve("node-b")),
            new StorageLayout(
                new FileObjectStore(bucket), root.resolve("cache-b"), root.resolve("cursors-b"), ""));
    List<Project.NameKey> projects =
        List.of(
            Project.nameKey("platform/one"),
            Project.nameKey("platform/two"),
            Project.nameKey("platform/three"));
    for (Project.NameKey project : projects) {
      nodeA.createRepository(project).close();
    }
    IndexEventTailer tailer =
        new IndexEventTailer(nodeA, (project, transaction) -> {}, GerritRuntime.DAEMON);

    store.reset();
    tailer.runOnce();
    assertEquals(1, store.count("LIST-versions manifests/"), "one listing enumerates every repository");
    assertEquals(0, store.repositoryManifestReads(), "manifests this node published are served from its cache");
    assertEquals(
        1,
        store.count("GET-if-changed catalog/manifest.pb"),
        "one authoritative catalog read for the names the catalog's own entries touched");
    assertEquals(
        0,
        store.count("GET log/*"),
        "the WAL entries this node published are replayed from its memory");

    store.reset();
    tailer.runOnce();
    assertEquals(1, store.count("LIST-versions manifests/"));
    assertEquals(0, store.repositoryManifestReads(), "an unchanged repository costs no read at all");
    assertEquals(0, store.count("GET-if-changed catalog/manifest.pb"), "nor the catalog");
    assertEquals(0, store.count("GET log/*"));

    ObjectId commit;
    try (Repository repository = nodeB.openRepository(projects.get(1))) {
      commit = WalGitRepositoryManagerTest.insertCommit(repository, "from node b");
      RefUpdate update = repository.updateRef(Constants.R_HEADS + "main");
      update.setNewObjectId(commit);
      assertEquals(RefUpdate.Result.NEW, update.update());
    }

    store.reset();
    tailer.runOnce();
    assertEquals(1, store.count("LIST-versions manifests/"));
    assertEquals(1, store.repositoryManifestReads(), "only the repository whose manifest version changed is read");
    assertEquals(1, store.count("GET log/*"), "its one entry, pack and ref update together, is replayed");
    assertEquals(0, store.writes());
  }

  @Test
  void opensReuseTheNodeViewWhenRevalidateOnOpenIsOff() throws Exception {
    CountingObjectStore store = new CountingObjectStore(new FileObjectStore(root.resolve("bucket")));
    WalGitRepositoryManager writer = manager(store, "1 h", true, "writer");
    WalGitRepositoryManager batch = manager(store, "1 h", false, "batch");
    Project.NameKey project = Project.nameKey("platform/budget");
    writer.createRepository(project).close();
    store.reset();

    batch.openRepository(project).close();
    assertEquals(1, store.repositoryManifestReads(), "the first open on a node reads once");
    store.reset();
    for (int i = 0; i < 5; i++) {
      batch.openRepository(project).close();
    }
    assertEquals(0, store.repositoryManifestReads(), "opens within the interval reuse the node's view");

    ObjectId tip;
    try (Repository repository = writer.openRepository(project)) {
      tip = insertChain(repository, 1);
      RefUpdate update = repository.updateRef(Constants.R_HEADS + "main");
      update.setNewObjectId(tip);
      assertEquals(RefUpdate.Result.NEW, update.update());
    }
    store.reset();
    try (Repository stale = batch.openRepository(project)) {
      assertEquals(0, store.repositoryManifestReads());
      assertNull(
          stale.exactRef(Constants.R_HEADS + "main"),
          "the trade-off: another node's write stays invisible for up to one interval");
    }
    try (Repository fresh = writer.openRepository(project)) {
      assertEquals(1, store.repositoryManifestReads(), "by default every open revalidates");
      assertEquals(tip, fresh.exactRef(Constants.R_HEADS + "main").getObjectId());
    }

    // The tailer's sweep confirms versions by listing and refreshes what changed, so a node with
    // revalidation on open off still adopts another node's write on its next sweep.
    ObjectId later;
    try (Repository repository = writer.openRepository(project)) {
      later = insertChain(repository, 1);
      RefUpdate update = repository.updateRef(Constants.R_HEADS + "later");
      update.setNewObjectId(later);
      assertEquals(RefUpdate.Result.NEW, update.update());
    }
    new IndexEventTailer(batch, (ignoredProject, transaction) -> {}, GerritRuntime.DAEMON).runOnce();
    store.reset();
    try (Repository swept = batch.openRepository(project)) {
      assertEquals(0, store.repositoryManifestReads(), "the sweep already validated the manifest");
      assertEquals(later, swept.exactRef(Constants.R_HEADS + "later").getObjectId());
    }

    WalGitRepositoryManager always = manager(store, "0", false, "always");
    store.reset();
    always.openRepository(project).close();
    always.openRepository(project).close();
    assertEquals(2, store.repositoryManifestReads(), "an interval of 0 keeps every open revalidating");
  }

  @Test
  void onlyNamesANodeDoesNotKnowReadTheCatalogAndTheyShareTheRead() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean hold = new AtomicBoolean();
    CountingObjectStore store =
        new CountingObjectStore(new FileObjectStore(root.resolve("bucket"))) {
          @Override
          public ConditionalRead getIfChanged(String key, String knownVersion) throws IOException {
            if (hold.get()) {
              try {
                release.await();
              } catch (InterruptedException interrupted) {
                throw new IOException(interrupted);
              }
            }
            return super.getIfChanged(key, knownVersion);
          }
        };
    WalGitRepositoryManager writer = manager(store, "1 h", true, "writer");
    WalGitRepositoryManager node = manager(store, "1 h", false, "node");
    Project.NameKey known = Project.nameKey("platform/known");
    Project.NameKey deleted = Project.nameKey("platform/deleted");
    writer.createRepository(known).close();
    writer.createRepository(deleted).close();
    writer.namespace().delete(deleted, false);
    node.openRepository(known).close();

    store.reset();
    long lookups = node.catalog().refLookups();
    assertThrows(
        RepositoryNotFoundException.class,
        () -> node.openRepository(Project.nameKey("platform/typo")));
    assertEquals(1, store.count(CATALOG_READ), "an unknown name reads the catalog once");
    for (int i = 0; i < 5; i++) {
      node.openRepository(known).close();
      assertThrows(RepositoryNotFoundException.class, () -> node.openRepository(deleted));
    }
    assertEquals(1, store.count(CATALOG_READ), "known and deleted names do not");
    assertEquals(lookups, node.catalog().refLookups(), "and still resolve from memory");

    store.reset();
    hold.set(true);
    List<Thread> scanners = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      Project.NameKey unknown = Project.nameKey("scan/" + i);
      scanners.add(Thread.ofPlatform().start(() -> node.getRepositoryStatus(unknown)));
    }
    while (!scanners.stream().allMatch(thread -> thread.getState() == Thread.State.WAITING)) {
      Thread.sleep(10);
    }
    node.openRepository(known).close();
    release.countDown();
    for (Thread scanner : scanners) {
      scanner.join();
    }
    assertEquals(2, store.count(CATALOG_READ), "lookups that waited share the next read");
  }

  @Test
  void aRestartedNodeSweepsWithoutReadingManifestsItsCursorsAlreadyName() throws Exception {
    CountingObjectStore store = new CountingObjectStore(new FileObjectStore(root.resolve("bucket")));
    WalGitRepositoryManager node = manager(store, "0");
    Project.NameKey project = Project.nameKey("platform/budget");
    node.createRepository(project).close();
    try (Repository repository = node.openRepository(project)) {
      ObjectId tip = insertChain(repository, 1);
      RefUpdate update = repository.updateRef(Constants.R_HEADS + "main");
      update.setNewObjectId(tip);
      assertEquals(RefUpdate.Result.NEW, update.update());
    }
    IndexEventApplier nothing = (ignoredProject, transaction) -> {};
    new IndexEventTailer(node, nothing, GerritRuntime.DAEMON).runOnce();
    IndexCursor cursor =
        new IndexCursorStore(node.manifestStore(project).indexCursorPath()).read();
    assertEquals(
        node.storage().listManifestVersions().get(node.idOf(project)), cursor.getManifestVersion());

    store.reset();
    // A new tailer is what a restarted daemon has: no memory of what it caught up to.
    new IndexEventTailer(node, nothing, GerritRuntime.DAEMON).runOnce();
    assertEquals(0, store.repositoryManifestReads(), "the listing alone proves the cursor is at the head");

    try (Repository repository = node.openRepository(project)) {
      ObjectId tip = insertChain(repository, 1);
      RefUpdate update = repository.updateRef(Constants.R_HEADS + "next");
      update.setNewObjectId(tip);
      assertEquals(RefUpdate.Result.NEW, update.update());
    }
    store.reset();
    AtomicLong replayed = new AtomicLong();
    new IndexEventTailer(
            node, (ignoredProject, transaction) -> replayed.incrementAndGet(), GerritRuntime.DAEMON)
        .runOnce();
    assertEquals(1, replayed.get(), "the changed repository is replayed");
    assertEquals(0, store.repositoryManifestReads(), "from the manifest this node itself published");
  }

  private WalGitRepositoryManager manager(ObjectStore store, String revalidateInterval) {
    return manager(store, revalidateInterval, true, "node");
  }

  private WalGitRepositoryManager manager(
      ObjectStore store, String revalidateInterval, boolean revalidateOnOpen, String node) {
    Config config = new Config();
    config.setString("walgerrit", null, "storagePath", root.resolve(node + "-cache").toString());
    config.setString(
        "walgerrit", null, "indexCursorPath", root.resolve(node + "-cursors").toString());
    config.setString("walgerrit", null, "manifestRevalidateInterval", revalidateInterval);
    config.setBoolean("walgerrit", null, "manifestRevalidateOnOpen", revalidateOnOpen);
    WalGitConfiguration configuration = WalGitConfiguration.from(config, root);
    return new WalGitRepositoryManager(
        configuration,
        new StorageLayout(
            store, configuration.storagePath(), configuration.indexCursorPath(), ""));
  }

  private static ObjectId insertChain(Repository repository, int commits) throws IOException {
    try (ObjectInserter inserter = repository.newObjectInserter()) {
      ObjectId parent = null;
      PersonIdent author = new PersonIdent("WalGerrit Test", "walgerrit@example.test");
      for (int i = 0; i < commits; i++) {
        ObjectId blob =
            inserter.insert(
                Constants.OBJ_BLOB, ("commit " + i + "\n").getBytes(StandardCharsets.UTF_8));
        TreeFormatter tree = new TreeFormatter();
        tree.append("README.md", FileMode.REGULAR_FILE, blob);
        ObjectId treeId = inserter.insert(tree);
        CommitBuilder commit = new CommitBuilder();
        commit.setTreeId(treeId);
        commit.setAuthor(author);
        commit.setCommitter(author);
        commit.setMessage("commit " + i);
        if (parent != null) {
          commit.setParentId(parent);
        }
        parent = inserter.insert(commit);
      }
      inserter.flush();
      return parent;
    }
  }

  private static int walk(Repository repository, ObjectId tip) throws IOException {
    int commits = 0;
    try (RevWalk walk = new RevWalk(repository)) {
      walk.markStart(walk.parseCommit(tip));
      for (RevCommit commit : walk) {
        walk.parseBody(commit);
        commits++;
      }
    }
    return commits;
  }

  /** Counts every object-store operation by kind and normalized key. */
  static class CountingObjectStore implements ObjectStore {
    private final ObjectStore delegate;
    private final Map<String, AtomicLong> counts = new ConcurrentSkipListMap<>();

    CountingObjectStore(ObjectStore delegate) {
      this.delegate = delegate;
    }

    long repositoryManifestReads() {
      return count("GET manifest.pb") + count("GET-if-changed manifest.pb");
    }

    long writes() {
      return counts.entrySet().stream()
          .filter(entry -> !entry.getKey().startsWith("GET") && !entry.getKey().startsWith("LIST"))
          .mapToLong(entry -> entry.getValue().get())
          .sum();
    }

    long count(String operation) {
      AtomicLong count = counts.get(operation);
      return count == null ? 0 : count.get();
    }

    void reset() {
      counts.clear();
    }

    @Override
    public String toString() {
      return counts.toString();
    }

    private void record(String operation, String key) {
      if (operation.startsWith("LIST")) {
        counts.computeIfAbsent(operation + " " + key, ignored -> new AtomicLong()).incrementAndGet();
        return;
      }
      String normalized = key.substring(key.lastIndexOf('/') + 1);
      if (key.startsWith("manifests/" + RepositoryId.CATALOG + "/")) {
        normalized = "catalog/" + normalized;
      } else if (key.contains("/log/auth-refs/")) {
        normalized = "auth-page";
      } else if (key.contains("/log/")) {
        normalized = "log/*";
      } else if (key.contains("/wal/")) {
        normalized = "wal/*." + key.substring(key.lastIndexOf('.') + 1);
      }
      counts.computeIfAbsent(operation + " " + normalized, ignored -> new AtomicLong())
          .incrementAndGet();
    }

    @Override
    public Optional<StoredObject> get(String key) throws IOException {
      record("GET", key);
      return delegate.get(key);
    }

    @Override
    public ConditionalRead getIfChanged(String key, String knownVersion) throws IOException {
      record(knownVersion == null ? "GET" : "GET-if-changed", key);
      return delegate.getIfChanged(key, knownVersion);
    }

    @Override
    public StoredObject putIfAbsent(String key, byte[] bytes) throws IOException {
      record("PUT-if-absent", key);
      return delegate.putIfAbsent(key, bytes);
    }

    @Override
    public StoredObject compareAndSwap(String key, String expectedVersion, byte[] bytes)
        throws IOException {
      record("CAS", key);
      return delegate.compareAndSwap(key, expectedVersion, bytes);
    }

    @Override
    public void uploadIfAbsent(String key, Path source) throws IOException {
      record("UPLOAD", key);
      delegate.uploadIfAbsent(key, source);
    }

    @Override
    public void download(String key, Path target) throws IOException {
      record("DOWNLOAD", key);
      delegate.download(key, target);
    }


    @Override
    public List<ObjectSummary> listWithVersions(String prefix) throws IOException {
      record("LIST-versions", prefix);
      return delegate.listWithVersions(prefix);
    }

    @Override
    public void delete(String key) throws IOException {
      record("DELETE", key);
      delegate.delete(key);
    }
  }
}
