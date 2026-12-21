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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gerrit.common.Nullable;
import com.google.gerrit.entities.Change;
import com.google.gerrit.entities.Project;
import com.google.gerrit.entities.RefNames;
import dev.walgerrit.ChangeMergedReconstruction.Fired;
import dev.walgerrit.ChangeMergedReconstruction.Merge;
import dev.walgerrit.ChangeMergedReconstruction.RefChange;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.eclipse.jgit.lib.BatchRefUpdate;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TestProtocol;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UploadPack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fetched merges owe no event; the reflog of the change's meta ref tells them apart. */
class FetchedMergesTest {
  private static final Project.NameKey PROJECT = Project.nameKey("platform/followed");
  private static final Project.NameKey UPSTREAM = Project.nameKey("platform/upstream");

  private static final Change.Id FETCHED = Change.id(1);
  private static final Change.Id SUBMITTED = Change.id(2);
  private static final Change.Id FORCED = Change.id(3);
  private static final Change.Id PUSHED = Change.id(4);
  private static final Change.Id UNLABELLED = Change.id(5);
  private static final Change.Id SUBMITTED_THEN_FETCHED = Change.id(6);

  /** Above 113 refs JGit stops folding a new table into the top of the stack at commit time. */
  private static final int STANDALONE_TABLE_REFS = 120;

  @TempDir Path root;

  @Test
  void onlyAMergeThatNothingButAFetchWroteOwesNoEvent() throws Exception {
    WalGitRepositoryManager node = node("node-a");
    ObjectId merge;
    try (Repository upstream = node.createRepository(UPSTREAM);
        Repository repository = node.createRepository(PROJECT)) {
      merge =
          WalGitRepositoryManagerTest.insertCommit(
              upstream, "Update patch set 1\n\nPatch-set: 1\nStatus: merged\n");
      move(upstream, FETCHED, ObjectId.zeroId(), merge, "merged");
      move(upstream, SUBMITTED_THEN_FETCHED, ObjectId.zeroId(), merge, "merged");

      fetch(upstream, repository, FETCHED);
      move(repository, SUBMITTED, ObjectId.zeroId(), merge, "merged");
      move(repository, FORCED, ObjectId.zeroId(), merge, "forced-merge");
      move(repository, PUSHED, ObjectId.zeroId(), merge, "push");
      move(repository, UNLABELLED, ObjectId.zeroId(), merge, null);

      // Submitted here, reset, then fetched: still owed.
      ObjectId open = WalGitRepositoryManagerTest.insertCommit(repository, "open");
      move(repository, SUBMITTED_THEN_FETCHED, ObjectId.zeroId(), open, "push");
      move(repository, SUBMITTED_THEN_FETCHED, open, merge, "merged");
      move(repository, SUBMITTED_THEN_FETCHED, merge, open, null);
      fetch(upstream, repository, SUBMITTED_THEN_FETCHED);

      addStandaloneTable(repository, merge);
    }
    assertOnlyFetchedOwesNothing(node, merge);

    // The same after compaction, on another node.
    assertTrue(reftables(node) > 1);
    assertEquals(Compactor.Outcome.COMPACTED, node.compactor().compact(PROJECT));
    assertEquals(1, reftables(node));
    assertOnlyFetchedOwesNothing(node("node-b"), merge);
  }

  private static void assertOnlyFetchedOwesNothing(WalGitRepositoryManager node, ObjectId merge)
      throws Exception {
    try (Repository repository = node.openRepository(PROJECT)) {
      assertTrue(fetched(repository, FETCHED, merge));
      for (Change.Id owed :
          List.of(SUBMITTED, FORCED, PUSHED, UNLABELLED, SUBMITTED_THEN_FETCHED)) {
        assertEquals(merge, repository.exactRef(RefNames.changeMetaRef(owed)).getObjectId());
        assertFalse(fetched(repository, owed, merge), "change " + owed);
      }
    }

    // Not recorded; dropped if already recorded.
    ChangeMergedReconstruction reconstruction =
        new ChangeMergedReconstruction(node, null, null, null, null);
    RefChange update = new RefChange(RefNames.changeMetaRef(FETCHED), ObjectId.zeroId(), merge);
    assertEquals(List.of(), reconstruction.mergesIn(PROJECT, List.of(update)));
    assertEquals(Fired.GONE, reconstruction.fire(PROJECT, closedByPush(FETCHED, merge)));
    // Events that cannot be rebuilt are still reported.
    assertEquals(Fired.NOT_BY_SUBMIT, reconstruction.fire(PROJECT, closedByPush(PUSHED, merge)));
  }

  private static boolean fetched(Repository repository, Change.Id change, ObjectId merge)
      throws Exception {
    return ChangeMergedReconstruction.fetched(repository, RefNames.changeMetaRef(change), merge);
  }

  private static Merge closedByPush(Change.Id change, ObjectId meta) {
    return new Merge(change, 1, meta, meta, null, null, Instant.EPOCH);
  }

  private WalGitRepositoryManager node(String site) {
    Config config = new Config();
    config.setString("walgerrit", null, "storagePath", root.resolve("store").toString());
    config.setString("walgerrit", null, "manifestRevalidateInterval", "0");
    config.setInt("walgerrit", null, "compactMinReftables", 2);
    return new WalGitRepositoryManager(WalGitConfiguration.from(config, root.resolve(site)));
  }

  private static void fetch(Repository upstream, Repository repository, Change.Id change)
      throws Exception {
    TestProtocol<Void> protocol =
        new TestProtocol<>((client, served) -> new UploadPack(served), null);
    URIish uri = protocol.register(null, upstream);
    String ref = RefNames.changeMetaRef(change);
    try (Transport transport = protocol.open(uri, repository, "upstream")) {
      transport.fetch(NullProgressMonitor.INSTANCE, List.of(new RefSpec("+" + ref + ":" + ref)));
    }
  }

  private static void move(
      Repository repository, Change.Id change, ObjectId from, ObjectId to, @Nullable String label)
      throws Exception {
    BatchRefUpdate batch = repository.getRefDatabase().newBatchUpdate();
    batch.setAllowNonFastForwards(true);
    if (label != null) {
      batch.setRefLogMessage(label, false);
    }
    execute(repository, batch.addCommand(command(RefNames.changeMetaRef(change), from, to)));
  }

  private static void addStandaloneTable(Repository repository, ObjectId commit) throws Exception {
    BatchRefUpdate batch = repository.getRefDatabase().newBatchUpdate();
    for (int i = 0; i < STANDALONE_TABLE_REFS; i++) {
      batch.addCommand(command(Constants.R_HEADS + i, ObjectId.zeroId(), commit));
    }
    execute(repository, batch);
  }

  private static ReceiveCommand command(String ref, ObjectId from, ObjectId to) {
    return new ReceiveCommand(from, to, ref);
  }

  private static void execute(Repository repository, BatchRefUpdate batch) throws Exception {
    try (RevWalk walk = new RevWalk(repository)) {
      batch.execute(walk, NullProgressMonitor.INSTANCE);
    }
    for (ReceiveCommand command : batch.getCommands()) {
      assertEquals(ReceiveCommand.Result.OK, command.getResult());
    }
  }

  private static long reftables(WalGitRepositoryManager node) throws Exception {
    return node.manifestStore(PROJECT).read().getPacksList().stream()
        .filter(CompactionPolicy::hasReftable)
        .count();
  }
}
