// Copyright (C) 2026 The Android Open Source Project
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
package com.google.gerrit.acceptance;

import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.gerrit.acceptance.config.GerritConfig;
import com.google.gerrit.extensions.events.ChangeIndexedListener;
import com.google.inject.Inject;
import com.google.inject.Module;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import org.junit.Test;

/** Branch moves replayed into the index of a daemon that tails its WalGerrit log. */
public class WalGerritBranchReplayIT extends AbstractDaemonTest {
  @Inject private ExtensionRegistry extensions;

  @Override
  public Module createModule() {
    return WalGerritTestSupport.indexModule();
  }

  @Test
  @GerritConfig(name = "index.type", value = "lucene")
  @GerritConfig(name = "index.accounts.commitWithin", value = "0")
  @GerritConfig(name = "index.changes_open.commitWithin", value = "0")
  @GerritConfig(name = "index.changes_closed.commitWithin", value = "0")
  @GerritConfig(name = "index.groups.commitWithin", value = "0")
  @GerritConfig(name = "index.projects.commitWithin", value = "0")
  @GerritConfig(name = "walgerrit.indexTailerEnabled", value = "true")
  @GerritConfig(name = "walgerrit.indexPollInterval", value = "200 ms")
  @GerritConfig(
      name = "change.mergeabilityComputationBehavior",
      value = "API_REF_UPDATED_AND_CHANGE_REINDEX")
  public void movesOfABranchDuringAReplayIndexItsOpenChangesOnce() throws Exception {
    var initial = testRepo.getRepository().resolve("HEAD");
    int conflicting = createChange("conflicts", "shared.txt", "review").getChange().getId().get();
    testRepo.reset(initial);
    int clean = createChange("merges", "review.txt", "review").getChange().getId().get();
    testRepo.reset(initial);

    Writes writes = new Writes();
    try (var registration = extensions.newRegistration().add(writes)) {
      writes.awaitQuiet();
      writes.counts.clear();
      writes.hold = new CountDownLatch(1);
      moveMaster("first.txt");
      assertThat(writes.started.await(30, SECONDS)).isTrue();
      moveMaster("second.txt");
      moveMaster("shared.txt");
      writes.hold.countDown();
      writes.awaitQuiet();
    }

    // Once for the first move, once for the two that landed while it was replayed.
    assertThat(writes.counts).containsExactly(conflicting, 2, clean, 2);
    assertThat(changeNumbers("is:open is:mergeable")).containsExactly(clean);
  }

  private void moveMaster(String file) throws Exception {
    pushFactory
        .create(admin.newIdent(), testRepo, "Add " + file, file, "master")
        .to("refs/heads/master")
        .assertOkStatus();
  }

  private List<Integer> changeNumbers(String query) throws Exception {
    return gApi.changes().query("project:" + project.get() + " " + query).get().stream()
        .map(change -> change._number)
        .toList();
  }

  /** Counts index writes per change and waits on {@code hold} when set. */
  private static final class Writes implements ChangeIndexedListener {
    final Map<Integer, Integer> counts = new ConcurrentHashMap<>();
    final CountDownLatch started = new CountDownLatch(1);
    volatile CountDownLatch hold;

    @Override
    public void onChangeIndexed(String projectName, int id) {
      counts.merge(id, 1, Integer::sum);
      CountDownLatch held = hold;
      if (held != null) {
        started.countDown();
        try {
          held.await(30, SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    @Override
    public void onChangeDeleted(int id) {}

    /** Waits for ten poll intervals without a write. */
    void awaitQuiet() throws InterruptedException {
      Map<Integer, Integer> before;
      do {
        before = Map.copyOf(counts);
        Thread.sleep(2_000);
      } while (!before.equals(counts));
    }
  }
}
