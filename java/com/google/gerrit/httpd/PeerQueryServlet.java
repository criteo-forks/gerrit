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

import com.google.gerrit.server.AccessPath;
import com.google.gerrit.server.CurrentUser;
import com.google.gerrit.server.PeerGitStream;
import com.google.gerrit.server.WriteForwarding;
import com.google.gerrit.server.index.change.ChangeIndexNotFreshException;
import com.google.gerrit.server.query.change.OutputStreamQuery;
import com.google.gerrit.server.query.change.SshChangeQuery;
import com.google.gson.JsonParseException;
import com.google.inject.Inject;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import java.io.IOException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/** Private handler for the built-in SSH change query, under the admitted request's identity. */
@Singleton
final class PeerQueryServlet extends HttpServlet {
  static final String ADMITTED = PeerQueryServlet.class.getName() + ".admitted";
  private final Provider<OutputStreamQuery> processor;
  private final Provider<CurrentUser> users;

  @Inject
  PeerQueryServlet(Provider<OutputStreamQuery> processor, Provider<CurrentUser> users) {
    this.processor = processor;
    this.users = users;
  }

  @Override
  protected void doPost(HttpServletRequest req, HttpServletResponse rsp) throws IOException {
    if (!PeerWriteFilter.isPeer(req) || !Boolean.TRUE.equals(req.getAttribute(ADMITTED))) {
      rsp.sendError(404);
      return;
    }
    byte[] body = req.getInputStream().readNBytes(WriteForwarding.MAX_SSH_QUERY_BYTES + 1);
    if (body.length != req.getContentLengthLong()) {
      rsp.sendError(400);
      return;
    }
    SshChangeQuery query;
    try {
      query = OutputStreamQuery.GSON.fromJson(new String(body, UTF_8), SshChangeQuery.class);
    } catch (JsonParseException e) {
      rsp.sendError(400);
      return;
    }
    if (query == null || query.format == null || query.query == null) {
      rsp.sendError(400);
      return;
    }
    users.get().setAccessPath(AccessPath.SSH_COMMAND);
    rsp.setContentType(WriteForwarding.SSH_RESULT_TYPE);
    try {
      PeerGitStream frames = new PeerGitStream(rsp.getOutputStream());
      query.execute(processor.get(), frames.stream(false));
      frames.finish(0);
    } catch (ChangeIndexNotFreshException e) {
      rsp.sendError(503);
    }
  }
}
