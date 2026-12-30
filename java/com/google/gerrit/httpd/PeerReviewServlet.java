// Copyright (C) 2010 The Android Open Source Project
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

package com.google.gerrit.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.flogger.FluentLogger;
import com.google.gerrit.common.Nullable;
import com.google.gerrit.exceptions.StorageException;
import com.google.gerrit.extensions.restapi.UnprocessableEntityException;
import com.google.gerrit.server.AccessPath;
import com.google.gerrit.server.CurrentUser;
import com.google.gerrit.server.PeerGitStream;
import com.google.gerrit.server.WriteForwarding;
import com.google.gerrit.server.cache.PerThreadCache;
import com.google.gerrit.server.change.PatchSetParser.Target;
import com.google.gerrit.server.change.SshReview;
import com.google.gerrit.server.index.change.ChangeIndexNotFreshException;
import com.google.gson.JsonParseException;
import com.google.inject.Inject;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import java.io.IOException;
import java.util.Set;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Private handler for the built-in SSH review, under the admitted request's identity.
 *
 * <p>Answers 200 before applying anything, so any other status means nothing was written.
 */
@Singleton
final class PeerReviewServlet extends HttpServlet {
  private static final long serialVersionUID = 1L;
  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  static final String ADMITTED = PeerReviewServlet.class.getName() + ".admitted";
  private final SshReview.Executor executor;
  private final Provider<CurrentUser> users;

  @Inject
  PeerReviewServlet(SshReview.Executor executor, Provider<CurrentUser> users) {
    this.executor = executor;
    this.users = users;
  }

  @Override
  protected void doPost(HttpServletRequest req, HttpServletResponse rsp) throws IOException {
    if (!PeerWriteFilter.isPeer(req) || !Boolean.TRUE.equals(req.getAttribute(ADMITTED))) {
      rsp.sendError(HttpServletResponse.SC_NOT_FOUND);
      return;
    }
    byte[] body = req.getInputStream().readNBytes(WriteForwarding.MAX_SSH_REVIEW_BYTES + 1);
    SshReview review = body.length == req.getContentLengthLong() ? parse(body) : null;
    if (review == null || review.patchSets == null || review.input == null) {
      rsp.sendError(HttpServletResponse.SC_BAD_REQUEST);
      return;
    }
    users.get().setAccessPath(AccessPath.SSH_COMMAND);
    try (PerThreadCache ignored = PerThreadCache.create()) {
      Set<Target> targets;
      try {
        targets = executor.resolve(review);
      } catch (UnprocessableEntityException e) {
        // The entry node may know the patch set, and otherwise reports the failure itself.
        PeerWriteFilter.refuse(rsp, "patch_set");
        return;
      } catch (ChangeIndexNotFreshException | StorageException e) {
        logger.atInfo().withCause(e).log("Cannot resolve %s for a peer", review.patchSets);
        rsp.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        return;
      }
      rsp.setContentType(WriteForwarding.SSH_REVIEW_RESULT_TYPE);
      rsp.flushBuffer();
      PeerGitStream frames = new PeerGitStream(rsp.getOutputStream());
      frames.finish(executor.apply(review, targets, frames.stream(true)) ? 0 : 1);
    }
  }

  @Nullable
  private static SshReview parse(byte[] body) {
    try {
      return SshReview.GSON.fromJson(new String(body, UTF_8), SshReview.class);
    } catch (JsonParseException e) {
      return null;
    }
  }
}
