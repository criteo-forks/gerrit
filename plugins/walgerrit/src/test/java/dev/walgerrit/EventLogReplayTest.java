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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gerrit.entities.Change;
import com.google.gerrit.entities.Project;
import com.google.gerrit.entities.RefNames;
import com.google.gerrit.server.config.GerritRuntime;
import dev.walgerrit.proto.StorageProto.IndexCursor;
import dev.walgerrit.proto.StorageProto.IndexUpdate;
import dev.walgerrit.proto.StorageProto.LogEntry;
import dev.walgerrit.proto.StorageProto.Manifest;
import dev.walgerrit.proto.StorageProto.RefTransaction;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Events travel in the WAL as EVENT entries and reach the tailers of the other nodes only. */
class EventLogReplayTest {
  @TempDir Path storagePath;

  @Test
  void indexUpdatesReachForeignNodesExceptChangesTheirRefUpdatesAlreadyReindex() throws Exception {
    WalGitRepositoryManager manager =
        new WalGitRepositoryManager(new WalGitConfiguration(BackendType.LOCAL, storagePath));
    Project.NameKey project = Project.nameKey("platform/index");
    manager.createRepository(project).close();
    ManifestStore store = manager.manifestStore(project);
    RecordingReindexer home = new RecordingReindexer();
    IndexEventTailer homeTailer = tailer(manager, home, storagePath.resolve("home-READY"), false);
    homeTailer.catchUp(project); // Seed the cursor past the repository's creation.
    home.transactions = 0;

    // A waiter may be released at this first journal entry, before change 7's later ref update.
    store.publishJournal(List.of(), IndexUpdate.newBuilder().addChanges(7).build());
    try (org.eclipse.jgit.lib.Repository repository = manager.openRepository(project)) {
      org.eclipse.jgit.lib.RefUpdate update = repository.updateRef("refs/changes/07/7/meta");
      update.setNewObjectId(WalGitRepositoryManagerTest.insertCommit(repository, "change 7"));
      assertEquals(org.eclipse.jgit.lib.RefUpdate.Result.NEW, update.update());
    }
    Manifest before = store.read();
    store.publishJournal(
        List.of(), IndexUpdate.newBuilder().addChanges(7).addChanges(9).addAccounts(3).build());
    LogEntry entry =
        store.readLogEntriesAfter(before.getHeadSeq(), before.getHeadTransactionId(), store.read(), 10)
            .get(0);
    assertEquals(LogEntry.Kind.INDEX, entry.getKind());
    assertEquals(List.of(7, 9), entry.getIndexUpdate().getChangesList());

    // The node that reindexed skips its own entry; the ref update is applied everywhere.
    homeTailer.catchUp(project);
    assertEquals(1, home.transactions);
    assertTrue(home.updates.isEmpty());

    // Another node reindexes the documents, minus change 7, which its ref update already covers.
    WalGitRepositoryManager other =
        new WalGitRepositoryManager(
            WalGitConfiguration.from(localConfig(), storagePath.resolve("other-site")));
    RecordingReindexer foreign = new RecordingReindexer();
    IndexEventTailer foreignTailer =
        tailer(other, foreign, storagePath.resolve("other-READY"), true);
    foreignTailer.catchUp(project);
    assertEquals(2, foreign.transactions, "the repository's creation and change 7");
    assertEquals(2, foreign.updates.size());
    assertEquals(
        Set.of(), foreign.skipped.get(0), "a later ref cannot satisfy an earlier checkpoint");
    assertEquals(List.of(7, 9), foreign.updates.get(1).getChangesList());
    assertEquals(Set.of(7), foreign.skipped.get(1));
    foreignTailer.catchUp(project);
    assertEquals(2, foreign.updates.size(), "an acknowledged entry is not replayed again");

    // A batch with both events and reindexed documents is one EVENT entry carrying both.
    before = store.read();
    store.publishJournal(
        List.of("{\"type\":\"comment-added\"}"), IndexUpdate.newBuilder().addChanges(11).build());
    entry =
        store.readLogEntriesAfter(before.getHeadSeq(), before.getHeadTransactionId(), store.read(), 10)
            .get(0);
    assertEquals(LogEntry.Kind.EVENT, entry.getKind());
    assertEquals(List.of(11), entry.getIndexUpdate().getChangesList());
    foreignTailer.catchUp(project);
    assertEquals(List.of(11), foreign.updates.get(2).getChangesList());
  }

  @Test
  void eachReplayIndexesTheOpenChangesOfAMovedBranchOnce() throws Exception {
    WalGitRepositoryManager manager =
        new WalGitRepositoryManager(new WalGitConfiguration(BackendType.LOCAL, storagePath));
    Project.NameKey project = Project.nameKey("platform/moves");
    manager.createRepository(project).close();
    ManifestStore store = manager.manifestStore(project);
    List<Set<Integer>> written = new ArrayList<>();
    List<Set<Integer>> skipped = new ArrayList<>();
    boolean[] failing = {false};
    IndexEventApplier branches =
        new IndexEventApplier() {
          @Override
          public void apply(Project.NameKey name, RefTransaction transaction) {
            throw new AssertionError("The tailer reports what the replay already indexed");
          }

          @Override
          public Applied applyReporting(
              Project.NameKey name, RefTransaction transaction, Set<Integer> alreadyReindexed) {
            if (failing[0] && !alreadyReindexed.isEmpty()) {
              throw new IllegalStateException("injected document write failure");
            }
            Set<Integer> open = new HashSet<>(Set.of(7, 9));
            open.removeAll(alreadyReindexed);
            written.add(open);
            return new Applied(open, Set.of());
          }

          @Override
          public void reindex(Project.NameKey name, IndexUpdate update, Set<Integer> already) {
            skipped.add(Set.copyOf(already));
          }
        };
    IndexEventTailer tailer = tailer(manager, branches, storagePath.resolve("READY"), true);
    tailer.catchUp(project);
    written.clear();

    moveBranch(manager, project, "one");
    moveBranch(manager, project, "two");
    store.publishJournal(List.of(), IndexUpdate.newBuilder().addChanges(7).addChanges(9).build());
    tailer.catchUp(project);
    assertEquals(List.of(Set.of(7, 9), Set.of()), written);
    assertEquals(List.of(Set.of(7, 9)), skipped, "the other node's writes are covered too");

    // The second move fails after the first one's cursor is saved: the retry starts from nothing.
    written.clear();
    moveBranch(manager, project, "three");
    moveBranch(manager, project, "four");
    failing[0] = true;
    assertThrows(IllegalStateException.class, () -> tailer.catchUp(project));
    tailer.catchUp(project);
    assertEquals(List.of(Set.of(7, 9), Set.of(7, 9)), written);
  }

  private static void moveBranch(
      WalGitRepositoryManager manager, Project.NameKey project, String message) throws Exception {
    try (org.eclipse.jgit.lib.Repository repository = manager.openRepository(project)) {
      org.eclipse.jgit.lib.RefUpdate update = repository.updateRef("refs/heads/main");
      update.setNewObjectId(WalGitRepositoryManagerTest.insertCommit(repository, message));
      update.forceUpdate();
    }
  }

  private IndexEventTailer tailer(
      WalGitRepositoryManager manager, IndexEventApplier applier, Path marker, boolean foreign) {
    IndexEventTailer tailer =
        new IndexEventTailer(
            manager, applier, GerritRuntime.DAEMON, "lucene", new org.eclipse.jgit.lib.Config(),
            new IndexEventReadiness(marker), null, EventReplayer.NONE);
    if (foreign) {
      tailer.foreignWriter(writer -> true);
    }
    return tailer;
  }

  private static final class RecordingReindexer implements IndexEventApplier {
    int transactions;
    final List<IndexUpdate> updates = new ArrayList<>();
    final List<Set<Integer>> skipped = new ArrayList<>();

    @Override
    public void apply(Project.NameKey project, RefTransaction transaction) {
      transactions++;
    }

    @Override
    public Applied applyReporting(
        Project.NameKey project, RefTransaction transaction, Set<Integer> alreadyReindexed) {
      apply(project, transaction);
      Set<Integer> indexed = new HashSet<>();
      for (var update : transaction.getUpdatesList()) {
        Change.Id id = Change.Id.fromRef(update.getName());
        if (id != null && RefNames.changeMetaRef(id).equals(update.getName())) {
          indexed.add(id.get());
        }
      }
      return new Applied(indexed, Set.of());
    }

    @Override
    public void reindex(Project.NameKey project, IndexUpdate update, Set<Integer> alreadyReindexed) {
      updates.add(update);
      skipped.add(Set.copyOf(alreadyReindexed));
    }
  }

  @Test
  void eventEntriesAreReplayedOnceOnForeignNodesAndSkippedAtHome() throws Exception {
    WalGitRepositoryManager manager =
        new WalGitRepositoryManager(new WalGitConfiguration(BackendType.LOCAL, storagePath));
    Project.NameKey project = Project.nameKey("platform/events");
    manager.createRepository(project).close();
    ManifestStore store = manager.manifestStore(project);
    List<LogEntry> replayed = new ArrayList<>();
    IndexEventTailer home =
        new IndexEventTailer(
            manager,
            (p, t) -> {},
            GerritRuntime.DAEMON,
            "lucene",
            new org.eclipse.jgit.lib.Config(),
            new IndexEventReadiness(storagePath.resolve("home-READY")),
            null,
            (p, entry) -> replayed.add(entry));
    home.catchUp(project);
    long headBefore = store.read().getHeadSeq();
    String transactionBefore = store.read().getHeadTransactionId();

    store.publishEvents(List.of("{\"type\":\"ref-updated\"}", "{\"type\":\"patchset-created\"}"));
    store.publishEvents(List.of());

    assertEquals(
        headBefore + 1, store.read().getHeadSeq(), "one entry per batch, none for an empty batch");
    LogEntry entry =
        store
            .readLogEntriesAfter(headBefore, transactionBefore, store.read(), 10)
            .get(0);
    assertEquals(LogEntry.Kind.EVENT, entry.getKind());
    assertEquals(2, entry.getEventJsonCount());
    assertTrue(ManifestStore.writtenOnThisHost(entry.getWriter()));

    // The node that fired the events already delivered them: its tailer skips the entry but
    // still advances its cursor past it.
    home.catchUp(project);
    assertTrue(replayed.isEmpty());
    IndexCursor cursor = new IndexCursorStore(store.indexCursorPath()).read();
    assertEquals(store.read().getHeadSeq(), cursor.getSequence());

    // Another node sees the entry as foreign and replays it exactly once.
    WalGitRepositoryManager other =
        new WalGitRepositoryManager(
            WalGitConfiguration.from(localConfig(), storagePath.resolve("other-site")));
    List<LogEntry> replayedElsewhere = new ArrayList<>();
    IndexEventTailer foreign =
        new IndexEventTailer(
            other, (p, t) -> {}, GerritRuntime.DAEMON, "lucene", new org.eclipse.jgit.lib.Config(),
            new IndexEventReadiness(storagePath.resolve("other-READY")), null,
            (p, e) -> replayedElsewhere.add(e));
    foreign.foreignWriter(writer -> true);
    foreign.catchUp(project);
    assertEquals(1, replayedElsewhere.size());
    assertEquals(2, replayedElsewhere.get(0).getEventJsonCount());
    foreign.catchUp(project);
    assertEquals(1, replayedElsewhere.size(), "an acknowledged entry is not replayed again");
  }

  private org.eclipse.jgit.lib.Config localConfig() {
    org.eclipse.jgit.lib.Config config = new org.eclipse.jgit.lib.Config();
    config.setString("walgerrit", null, "storagePath", storagePath.toString());
    return config;
  }
}
