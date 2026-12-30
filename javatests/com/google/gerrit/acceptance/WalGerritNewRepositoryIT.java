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
import static com.google.gerrit.testing.GerritJUnit.assertThrows;

import com.google.gerrit.acceptance.config.GerritConfig;
import com.google.gerrit.extensions.api.projects.ProjectInput;
import com.google.gerrit.extensions.restapi.Url;
import java.util.List;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Ref;
import org.junit.Test;
import org.junit.runner.Description;

/** Two daemons on one store, without replay between them. */
public class WalGerritNewRepositoryIT extends AbstractDaemonTest {
  @Test
  @GerritConfig(name = "walgerrit.manifestRevalidateOnOpen", value = "false")
  @GerritConfig(name = "walgerrit.manifestRevalidateInterval", value = "1 h")
  public void aRepositoryCreatedOnAnotherNodeIsServedBeforeItsCreationIsReplayed()
      throws Exception {
    String lookedUpBefore = name("looked-up-before");
    String neverLookedUp = name("never-looked-up");
    adminRestSession.get(resource(lookedUpBefore)).assertNotFound();
    assertThrows(TransportException.class, () -> lsRemote(lookedUpBefore));

    try (GerritServer other = startOtherNode()) {
      RestSession otherSession = new GerritServerRestSession(other, admin);
      ProjectInput input = new ProjectInput();
      input.createEmptyCommit = true;
      for (String created : List.of(lookedUpBefore, neverLookedUp)) {
        otherSession.put(resource(created), input).assertCreated();

        assertThat(lsRemote(created)).contains("refs/heads/master");
        adminRestSession.get(resource(created)).assertOK();
      }
    }
  }

  private GerritServer startOtherNode() throws Exception {
    return GerritServer.start(
        GerritServer.Description.forTestClass(
            Description.createTestDescription(getClass(), "other node"), configName),
        new Config(),
        sitePaths.site_path,
        null,
        null,
        null,
        null);
  }

  private List<String> lsRemote(String projectName) throws Exception {
    return Git.lsRemoteRepository()
        .setRemote(admin.getHttpUrl(server) + "/a/" + projectName)
        .call()
        .stream()
        .map(Ref::getName)
        .toList();
  }

  private static String resource(String projectName) {
    return "/projects/" + Url.encode(projectName);
  }
}
