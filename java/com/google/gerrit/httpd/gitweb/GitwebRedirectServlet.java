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

package com.google.gerrit.httpd.gitweb;

import static java.nio.charset.StandardCharsets.UTF_8;
import static javax.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static javax.servlet.http.HttpServletResponse.SC_FOUND;
import static javax.servlet.http.HttpServletResponse.SC_GONE;

import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.escape.Escaper;
import com.google.common.html.HtmlEscapers;
import com.google.common.net.HttpHeaders;
import com.google.common.net.UrlEscapers;
import com.google.gerrit.common.Nullable;
import com.google.gerrit.util.http.CacheHeaders;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.servlet.ServletModule;
import java.io.IOException;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Redirects gitweb links to the matching gitiles pages on a server without gitweb.
 *
 * <p>Only the URL is rewritten. No repository is read, so gitiles applies its own read checks to
 * the target.
 */
@Singleton
public class GitwebRedirectServlet extends HttpServlet {
  private static final long serialVersionUID = 1L;

  private static final String GITILES = "/plugins/gitiles/";
  private static final Splitter PARAMS = Splitter.on(CharMatcher.anyOf(";&")).omitEmptyStrings();
  private static final Splitter SLASHES = Splitter.on('/');
  private static final CharMatcher SLASH = CharMatcher.is('/');
  private static final Escaper SEGMENT = UrlEscapers.urlPathSegmentEscaper();
  private static final Escaper HTML = HtmlEscapers.htmlEscaper();
  private static final Pattern OBJECT_ID = Pattern.compile("[0-9a-fA-F]{4,64}");

  public static Module module() {
    return new ServletModule() {
      @Override
      protected void configureServlets() {
        serveRegex("^/(?:a/)?gitweb").with(GitwebRedirectServlet.class);
      }
    };
  }

  @Override
  protected void doGet(HttpServletRequest req, HttpServletResponse rsp) throws IOException {
    CacheHeaders.setNotCacheable(rsp);
    String base = gitilesBase(req);
    Answer answer;
    try {
      answer = answer(params(req.getQueryString()), base);
    } catch (IllegalArgumentException e) {
      answer = Answer.refuse(SC_BAD_REQUEST, "Invalid gitweb link: " + e.getMessage(), base);
    }
    if (answer.location() != null) {
      rsp.setStatus(SC_FOUND);
      rsp.setHeader(HttpHeaders.LOCATION, answer.location());
      return;
    }
    String link = answer.link();
    String body;
    String accept = req.getHeader(HttpHeaders.ACCEPT);
    if (accept != null && accept.contains("text/html")) {
      rsp.setContentType("text/html");
      body = "<!DOCTYPE html>\n<title>gitweb</title>\n<p>" + HTML.escape(answer.message()) + "\n";
      if (link != null) {
        body += "<p><a href=\"" + HTML.escape(link) + "\">" + HTML.escape(link) + "</a>\n";
      }
    } else {
      rsp.setContentType("text/plain");
      body = answer.message() + "\n" + (link != null ? link + "\n" : "");
    }
    rsp.setStatus(answer.status());
    rsp.setCharacterEncoding(UTF_8.name());
    rsp.getWriter().write(body);
  }

  /**
   * Keeps {@code /a/} for callers that send credentials in a header, which Gerrit reads only there.
   * A browser session reaches gitiles without it.
   */
  private static String gitilesBase(HttpServletRequest req) {
    String path = req.getRequestURI().substring(req.getContextPath().length());
    boolean api = path.startsWith("/a/") && req.getHeader(HttpHeaders.AUTHORIZATION) != null;
    return req.getContextPath() + (api ? "/a" : "") + GITILES;
  }

  private static Answer answer(Map<String, String> q, String base) {
    String project = q.get("p");
    String action = q.get("a");
    if (project == null) {
      if (action == null || action.equals("project_list")) {
        return Answer.redirect(base);
      }
      throw new IllegalArgumentException("no project (p)");
    }
    project = SLASH.trimFrom(project);
    if (project.endsWith(".git")) {
      project = project.substring(0, project.length() - ".git".length());
    }
    String repo = base + path(project);
    String file = q.containsKey("f") ? path(q.get("f")) : null;
    String h = q.get("h");
    String hb = q.get("hb");
    String hp = q.get("hp");
    String hpb = q.get("hpb");
    if (action == null) {
      // gitweb picks the view from the object type; Gerrit's own file links carry only hb and f.
      action = file != null ? "blob" : h != null ? "commit" : "summary";
    }
    return switch (action) {
      case "summary" -> Answer.redirect(repo + "/");
      case "commit" -> Answer.redirect(repo + "/+/" + rev(h != null ? h : hb));
      case "commitdiff" -> {
        String commit = rev(h != null ? h : hb);
        if (hp != null && hp.startsWith("-")) {
          yield Answer.refuse(
              SC_GONE,
              "Gitiles has no equivalent of the gitweb " + hp + " diff.",
              repo + "/+/" + commit);
        }
        yield Answer.redirect(
            repo + "/+/" + (hp != null ? rev(hp) + ".." + commit : commit + "%5E!") + "/");
      }
      case "log", "shortlog" -> Answer.redirect(repo + "/+log/" + range(hp, h));
      case "history" ->
          Answer.redirect(repo + "/+log/" + range(hpb, hb) + (file != null ? "/" + file : ""));
      case "tree" -> {
        if (h != null && !OBJECT_ID.matcher(h).matches()) {
          yield Answer.redirect(repo + "/+/" + rev(h) + "/");
        }
        if (h != null && hb == null) {
          yield Answer.refuse(
              SC_GONE,
              "Gitiles cannot open a directory by its tree id, and this link has no hb.",
              repo + "/");
        }
        yield Answer.redirect(repo + "/+/" + rev(hb) + "/" + (file != null ? file : ""));
      }
      case "blob" -> {
        if (file == null || (h != null && hb == null)) {
          yield Answer.refuse(
              SC_GONE,
              "Gitiles cannot open a file by its blob id. The link below may show another version.",
              file != null ? repo + "/+show/HEAD/" + file : repo + "/");
        }
        yield Answer.redirect(repo + "/+show/" + rev(hb) + "/" + file);
      }
      case "blob_plain" ->
          file != null
              ? Answer.refuse(
                  SC_GONE,
                  "Gitiles has no raw file download. Its file view below returns the file"
                      + " base64-encoded with ?format=TEXT.",
                  repo + "/+show/" + rev(hb) + "/" + file)
              : Answer.refuse(SC_GONE, "Gitiles has no raw file download.", repo + "/");
      default ->
          Answer.refuse(
              SC_GONE, "gitweb action \"" + action + "\" has no gitiles equivalent.", repo + "/");
    };
  }

  private static String range(@Nullable String from, @Nullable String to) {
    return (from != null ? rev(from) + ".." : "") + rev(to);
  }

  private static String rev(@Nullable String rev) {
    return rev != null ? path(rev) : "HEAD";
  }

  private static String path(String value) {
    StringBuilder escaped = new StringBuilder();
    for (String segment : SLASHES.split(SLASH.trimFrom(value))) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new IllegalArgumentException("bad path " + value);
      }
      escaped.append(escaped.length() > 0 ? "/" : "").append(SEGMENT.escape(segment));
    }
    return escaped.toString();
  }

  /** Keeps the first value of a repeated parameter, even an empty one, matching gitweb. */
  private static Map<String, String> params(@Nullable String query) {
    Map<String, String> params = new HashMap<>();
    if (query != null) {
      for (String pair : PARAMS.split(query)) {
        int eq = pair.indexOf('=');
        if (eq > 0) {
          params.putIfAbsent(
              URLDecoder.decode(pair.substring(0, eq), UTF_8),
              URLDecoder.decode(pair.substring(eq + 1), UTF_8));
        }
      }
    }
    params.values().removeIf(String::isEmpty);
    return params;
  }

  private record Answer(
      int status, @Nullable String location, String message, @Nullable String link) {
    static Answer redirect(String location) {
      return new Answer(SC_FOUND, location, "", null);
    }

    static Answer refuse(int status, String message, @Nullable String link) {
      return new Answer(status, null, message, link);
    }
  }
}
