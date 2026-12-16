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

package com.google.gerrit.httpd.auth.oauth;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Strings;
import com.google.common.hash.Hashing;
import com.google.gerrit.common.Nullable;
import com.google.gerrit.httpd.auth.oauth.OAuthLoginStateCodec.State;
import com.google.gerrit.server.config.AuthConfig;
import com.google.gerrit.server.util.time.TimeUtil;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/** Pending logins for one browser. Signed cookies travel between replicas. */
final class OAuthLoginStateStore {
  static final Duration MAX_AGE = Duration.ofMinutes(10);
  static final int MAX_PENDING = 4;
  static final String LEGACY = "GerritOAuthLogin";
  private static final Pattern COOKIE_NAME = Pattern.compile(LEGACY + "_[0-9a-f]{32}");

  private final AuthConfig authConfig;
  @Nullable private final OAuthLoginStateCodec codec;
  private final LinkedHashMap<String, State> pending = new LinkedHashMap<>();

  OAuthLoginStateStore(AuthConfig authConfig, byte[] key) {
    this.authConfig = authConfig;
    codec = key == null || key.length == 0 ? null : new OAuthLoginStateCodec(key);
  }

  void save(HttpServletRequest req, HttpServletResponse rsp, State login) {
    if (codec == null) {
      synchronized (pending) {
        pending.put(login.state(), login);
        if (pending.size() > MAX_PENDING) {
          pending.pollFirstEntry();
        }
      }
      return;
    }

    long now = TimeUtil.nowMs();
    List<State> active = new ArrayList<>();
    State legacy = null;
    for (Cookie c : cookies(req)) {
      if (LEGACY.equals(c.getName())) {
        legacy = codec.decode(c.getValue(), now);
      } else if (COOKIE_NAME.matcher(c.getName()).matches()) {
        State saved = codec.decode(c.getValue(), now);
        if (saved != null && name(saved.state()).equals(c.getName())) {
          active.add(saved);
        } else {
          rsp.addCookie(cookie(req, c.getName(), "", 0));
        }
      }
    }
    boolean legacyOnly = legacy != null && !active.contains(legacy);
    active.sort(Comparator.comparingLong(State::expiresAtMillis));
    while (active.size() >= MAX_PENDING) {
      rsp.addCookie(cookie(req, name(active.removeFirst().state()), "", 0));
    }

    String value = codec.encode(login);
    int age = (int) MAX_AGE.toSeconds();
    rsp.addCookie(cookie(req, name(login.state()), value, age));
    // Keep a copy for single-cookie nodes unless it would displace a login with no other copy.
    if (login.simpleSso() && !legacyOnly) {
      rsp.addCookie(cookie(req, LEGACY, value, age));
    }
  }

  @Nullable
  State take(HttpServletRequest req, HttpServletResponse rsp, String state) {
    long now = TimeUtil.nowMs();
    if (codec == null) {
      synchronized (pending) {
        State login = pending.remove(state);
        return login != null && login.expiresAtMillis() > now ? login : null;
      }
    }

    String name = name(state);
    Cookie selected = null;
    Cookie legacy = null;
    for (Cookie c : cookies(req)) {
      if (name.equals(c.getName())) {
        selected = c;
      } else if (LEGACY.equals(c.getName())) {
        legacy = c;
      }
    }
    Cookie source = selected != null ? selected : legacy;
    if (source == null) {
      return null;
    }
    State login = codec.decode(source.getValue(), now);
    if (login == null
        || !MessageDigest.isEqual(state.getBytes(UTF_8), login.state().getBytes(UTF_8))) {
      return null;
    }
    if (selected != null) {
      rsp.addCookie(cookie(req, name, "", 0));
    }
    if (legacy != null && source.getValue().equals(legacy.getValue())) {
      rsp.addCookie(cookie(req, LEGACY, "", 0));
    }
    return login;
  }

  void clear() {
    synchronized (pending) {
      pending.clear();
    }
  }

  private static String name(String state) {
    return LEGACY + "_" + Hashing.sha256().hashString(state, UTF_8).toString().substring(0, 32);
  }

  private static Cookie[] cookies(HttpServletRequest req) {
    Cookie[] cookies = req.getCookies();
    return cookies == null ? new Cookie[0] : cookies;
  }

  private Cookie cookie(HttpServletRequest req, String name, String value, int maxAgeSeconds) {
    String path = authConfig.getCookiePath();
    if (Strings.isNullOrEmpty(path)) {
      path = Strings.isNullOrEmpty(req.getContextPath()) ? "/" : req.getContextPath();
    }
    Cookie c = new Cookie(name, value);
    String domain = authConfig.getCookieDomain();
    if (!Strings.isNullOrEmpty(domain)) {
      c.setDomain(domain);
    }
    c.setPath(path);
    c.setMaxAge(maxAgeSeconds);
    c.setSecure(req.isSecure() || "https".equals(req.getScheme()));
    c.setHttpOnly(true);
    return c;
  }
}
