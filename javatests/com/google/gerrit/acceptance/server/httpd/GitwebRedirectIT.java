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

package com.google.gerrit.acceptance.server.httpd;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.net.HttpHeaders;
import com.google.gerrit.acceptance.AbstractDaemonTest;
import com.google.gerrit.acceptance.RestResponse;
import com.google.gerrit.acceptance.config.GerritConfig;
import java.util.Base64;
import org.apache.http.HttpStatus;
import org.apache.http.client.fluent.Executor;
import org.apache.http.client.fluent.Request;
import org.apache.http.impl.client.BasicCookieStore;
import org.apache.http.impl.client.HttpClientBuilder;
import org.junit.Test;

public class GitwebRedirectIT extends AbstractDaemonTest {
  private static final String SHA = "8dd8ebb43a4229e2bafb676796b99bc5c84a5d59";
  private static final String BLOB = "3c3ca82cca6029ca36fa008ac62ff41bc06101d1";
  private static final String SOX = "/plugins/gitiles/sox-rnd/sox-review/";

  @Test
  public void linksInDocsRedirectToGitiles() throws Exception {
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=blob;f=sox-05.2/roles.py;h=" + BLOB + ";hb=HEAD",
        SOX + "+show/HEAD/sox-05.2/roles.py");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;hb=" + SHA + ";f=tools/list.py",
        SOX + "+show/" + SHA + "/tools/list.py");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=blob;f=README.md", SOX + "+show/HEAD/README.md");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=tree;h=refs/heads/release;hb=HEAD",
        SOX + "+/refs/heads/release/");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=tree;f=Schema+Objects/Stored+Procedures;hb=HEAD",
        SOX + "+/HEAD/Schema%20Objects/Stored%20Procedures");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=history;f=sox-05.2/roles.py;h=" + BLOB + ";hb=HEAD",
        SOX + "+log/HEAD/sox-05.2/roles.py");
    assertRedirect("/gitweb?h=" + SHA + "&a=commit&p=sox-rnd/sox-review.git", SOX + "+/" + SHA);
    assertRedirect("/gitweb?p=sox-rnd/sox-review.git;h=" + SHA, SOX + "+/" + SHA);
    assertRedirect("/gitweb?p=sox-rnd/sox-review.git;a=summary", SOX);
    assertRedirect("/gitweb?p=sox-rnd%2Fsox-review", SOX);
    assertRedirect("/gitweb", "/plugins/gitiles/");
  }

  @Test
  public void commitAndLogLinksRedirectToDiffsAndRanges() throws Exception {
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=commitdiff;h=" + SHA, SOX + "+/" + SHA + "%5E!/");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=commitdiff;hp=v1.0;h=" + SHA,
        SOX + "+/v1.0.." + SHA + "/");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=log;h=refs/heads/topic/dashboard",
        SOX + "+log/refs/heads/topic/dashboard");
    assertRedirect("/gitweb?p=sox-rnd/sox-review.git;a=shortlog;hp=v1.0", SOX + "+log/v1.0..HEAD");
    assertRedirect(
        "/gitweb?p=sox-rnd/sox-review.git;a=history;f=tools;hpb=v1.0;hb=v2.0",
        SOX + "+log/v1.0..v2.0/tools");
  }

  @Test
  public void linksGitilesCannotServeAreExplainedNotRedirected() throws Exception {
    RestResponse raw =
        fetch(
            "/a/gitweb?p=sox-rnd/sox-review.git;a=blob_plain;f=sox-05.2/roles.py;hb=HEAD",
            HttpHeaders.AUTHORIZATION,
            basic());
    assertThat(raw.getStatusCode()).isEqualTo(HttpStatus.SC_GONE);
    assertThat(raw.getHeader(HttpHeaders.LOCATION)).isNull();
    assertThat(raw.getHeader(HttpHeaders.CONTENT_TYPE)).startsWith("text/plain");
    assertThat(raw.getEntityContent()).endsWith("\n/a" + SOX + "+show/HEAD/sox-05.2/roles.py");

    RestResponse byId =
        fetch(
            "/gitweb?p=sox-rnd/sox-review.git;a=blob;f=sox-05.2/roles.py;h=" + BLOB,
            HttpHeaders.ACCEPT,
            "text/html,application/xhtml+xml");
    assertThat(byId.getStatusCode()).isEqualTo(HttpStatus.SC_GONE);
    assertThat(byId.getHeader(HttpHeaders.CONTENT_TYPE)).startsWith("text/html");
    assertThat(byId.getEntityContent())
        .contains("<a href=\"" + SOX + "+show/HEAD/sox-05.2/roles.py\">");

    assertGone(
        "/gitweb?p=sox-rnd/sox-review.git;a=commitdiff;h=" + SHA + ";hp=--cc", SOX + "+/" + SHA);
    assertGone("/gitweb?p=sox-rnd/sox-review.git;a=tree;h=" + SHA, SOX);
    assertGone("/gitweb?p=sox-rnd/sox-review.git;a=snapshot;h=" + SHA + ";sf=tgz", SOX);
    assertGone("/gitweb?p=sox-rnd/sox-review.git;a=search;s=roles;st=grep", SOX);
    assertGone("/gitweb?p=sox-rnd/sox-review.git;a=blobdiff;f=a.py;hpb=" + SHA + ";hb=HEAD", SOX);

    fetch("/gitweb?a=blob;f=sox-05.2/roles.py").assertBadRequest();
    fetch("/gitweb?p=sox-rnd/../All-Projects.git;a=summary").assertBadRequest();
    fetch("/gitweb?p=sox-rnd/sox-review.git;a=blob;f=../secret;hb=HEAD").assertBadRequest();
  }

  @Test
  @GerritConfig(name = "auth.type", value = "DEVELOPMENT_BECOME_ANY_ACCOUNT")
  public void apiClientsKeepTheApiPrefixAndBrowsersDropIt() throws Exception {
    String link = "/a/gitweb?p=sox-rnd/sox-review.git;a=summary";
    fetch(link).assertStatus(HttpStatus.SC_UNAUTHORIZED);
    fetch(link, HttpHeaders.AUTHORIZATION, basic()).assertTemporaryRedirectUri("/a" + SOX);

    BasicCookieStore cookies = new BasicCookieStore();
    Executor browser =
        Executor.newInstance(HttpClientBuilder.create().disableRedirectHandling().build())
            .use(cookies);
    browser.execute(Request.Get(url("/login/?account_id=" + user.id().get()))).discardContent();
    new RestResponse(browser.execute(Request.Get(url(link))).returnResponse())
        .assertTemporaryRedirectUri(SOX);
  }

  private void assertRedirect(String link, String location) throws Exception {
    RestResponse r = fetch(link);
    r.assertTemporaryRedirectUri(location);
    assertThat(r.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-cache");
  }

  private void assertGone(String link, String target) throws Exception {
    RestResponse r = fetch(link);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SC_GONE);
    assertThat(r.getEntityContent()).endsWith("\n" + target);
  }

  private RestResponse fetch(String link, String... headers) throws Exception {
    Request req = Request.Get(url(link));
    for (int i = 0; i < headers.length; i += 2) {
      req.addHeader(headers[i], headers[i + 1]);
    }
    return anonymousRestSession.execute(req);
  }

  private String basic() {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((admin.username() + ":" + admin.httpPassword()).getBytes(UTF_8));
  }

  private String url(String path) {
    return anonymousRestSession.url() + path;
  }
}
