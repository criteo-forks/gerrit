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
package com.google.gerrit.server.change;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.flogger.FluentLogger;
import com.google.gerrit.common.Nullable;
import com.google.gerrit.entities.Change;
import com.google.gerrit.entities.Project;
import com.google.gerrit.extensions.api.GerritApi;
import com.google.gerrit.extensions.api.changes.AbandonInput;
import com.google.gerrit.extensions.api.changes.ChangeApi;
import com.google.gerrit.extensions.api.changes.MoveInput;
import com.google.gerrit.extensions.api.changes.RestoreInput;
import com.google.gerrit.extensions.api.changes.ReviewInput;
import com.google.gerrit.extensions.restapi.ResourceConflictException;
import com.google.gerrit.extensions.restapi.ResourceNotFoundException;
import com.google.gerrit.extensions.restapi.RestApiException;
import com.google.gerrit.extensions.restapi.UnprocessableEntityException;
import com.google.gerrit.json.OutputFormat;
import com.google.gerrit.server.change.PatchSetParser.Target;
import com.google.gerrit.server.project.NoSuchChangeException;
import com.google.gerrit.server.update.RetryHelper;
import com.google.gerrit.server.update.RetryableAction.ActionType;
import com.google.gson.Gson;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Parsed built-in SSH review options. Both executors resolve and apply them the same way. */
public class SshReview {
  public static final Gson GSON =
      OutputFormat.JSON_COMPACT.newGsonBuilder().serializeNulls().create();

  /** Commits or {@code CHANGE,PATCHSET} pairs, each with the branch to search or null. */
  public Map<String, String> patchSets = new LinkedHashMap<>();

  @Nullable public String project;
  public ReviewInput input;

  /** Whether the client wrote {@link #input} itself; no other action goes with it. */
  public boolean json;

  @Nullable public String message;
  public boolean abandon;
  public boolean restore;
  @Nullable public String moveTo;
  public boolean rebase;
  public boolean submit;

  @Singleton
  public static class Executor {
    private static final FluentLogger logger = FluentLogger.forEnclosingClass();

    private final PatchSetParser parser;
    private final GerritApi api;
    private final RetryHelper retryHelper;

    @Inject
    Executor(PatchSetParser parser, GerritApi api, RetryHelper retryHelper) {
      this.parser = parser;
      this.api = api;
      this.retryHelper = retryHelper;
    }

    /** Finds every patch set and writes nothing. */
    public Set<Target> resolve(SshReview review) throws UnprocessableEntityException {
      Project.NameKey project = review.project == null ? null : Project.nameKey(review.project);
      Set<Target> targets = new LinkedHashSet<>();
      for (Map.Entry<String, String> patchSet : review.patchSets.entrySet()) {
        targets.add(parser.parse(patchSet.getKey(), project, patchSet.getValue()));
      }
      return targets;
    }

    /**
     * Applies the review to each patch set and writes failures to {@code err}.
     *
     * @return whether all succeeded
     */
    public boolean apply(SshReview review, Set<Target> targets, OutputStream err)
        throws IOException {
      boolean ok = true;
      for (Target target : targets) {
        Change.Id change = target.patchSet().id().changeId();
        String failure;
        try {
          apply(review, target);
          continue;
        } catch (NoSuchChangeException e) {
          failure = "error: no such change " + change;
        } catch (Exception e) {
          if (review.json && e instanceof RestApiException) {
            failure = "error: " + e.getMessage() + "\n";
          } else if (e instanceof RestApiException
              || (!review.json && e instanceof IllegalStateException)) {
            failure = "error: fatal: " + e.getMessage() + "\n";
          } else {
            failure =
                "fatal: internal server error while reviewing " + target.patchSet().id() + "\n";
            logger.atSevere().withCause(e).log(
                "internal error while reviewing %s", target.patchSet().id());
          }
        }
        ok = false;
        err.write((failure + "\n").getBytes(UTF_8));
      }
      return ok;
    }

    private void apply(SshReview review, Target target) throws Exception {
      if (review.restore) {
        RestoreInput input = new RestoreInput();
        input.message = review.message;
        change(review, target).restore(input);
      }
      post(review, target);
      if (review.abandon) {
        AbandonInput input = new AbandonInput();
        input.message = review.message;
        change(review, target).abandon(input);
      }
      if (review.moveTo != null) {
        MoveInput input = new MoveInput();
        input.destinationBranch = review.moveTo;
        input.message = review.message;
        change(review, target).move(input);
      }
      if (review.rebase) {
        change(review, target).revision(target.patchSet().commitId().name()).rebase();
      }
      if (review.submit) {
        change(review, target).revision(target.patchSet().commitId().name()).submit();
      }
    }

    private void post(SshReview review, Target target) throws Exception {
      if (review.project == null) {
        logger.atWarning().log(
            "Deprecated usage of review command: missing project for change number %d, patchset %d",
            target.patchSet().id().changeId().get(), target.patchSet().number());
      }
      // Posting a review changes its input.
      ReviewInput input = GSON.fromJson(GSON.toJson(review.input), ReviewInput.class);
      @SuppressWarnings("unused")
      var unused =
          retryHelper
              .action(
                  ActionType.CHANGE_UPDATE,
                  "applyReview",
                  () -> {
                    change(review, target).revision(target.patchSet().number()).review(input);
                    return null;
                  })
              .call();
    }

    private ChangeApi change(SshReview review, Target target) throws RestApiException {
      Change.Id id = target.patchSet().id().changeId();
      try {
        return api.changes().id(target.project().get(), id.get());
      } catch (ResourceNotFoundException | ResourceConflictException e) {
        if (review.project == null) {
          // The message names the project, which the caller did not give and may not see.
          throw new NoSuchChangeException(id, e);
        }
        throw e;
      }
    }
  }
}
