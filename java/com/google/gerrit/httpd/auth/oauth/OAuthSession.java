// Copyright (C) 2015 The Android Open Source Project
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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static javax.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static javax.servlet.http.HttpServletResponse.SC_FORBIDDEN;

import com.google.common.base.CharMatcher;
import com.google.common.base.Strings;
import com.google.common.flogger.FluentLogger;
import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.gerrit.auth.oauth.OAuthTokenCache;
import com.google.gerrit.common.Nullable;
import com.google.gerrit.entities.Account;
import com.google.gerrit.extensions.auth.oauth.OAuthServiceProvider;
import com.google.gerrit.extensions.auth.oauth.OAuthToken;
import com.google.gerrit.extensions.auth.oauth.OAuthUserInfo;
import com.google.gerrit.extensions.auth.oauth.OAuthVerifier;
import com.google.gerrit.extensions.registration.DynamicItem;
import com.google.gerrit.extensions.restapi.Url;
import com.google.gerrit.httpd.CanonicalWebUrl;
import com.google.gerrit.httpd.WebSession;
import com.google.gerrit.httpd.WebSessionSigningKeyModule;
import com.google.gerrit.httpd.auth.oauth.OAuthLoginStateCodec.State;
import com.google.gerrit.server.account.AccountException;
import com.google.gerrit.server.account.AccountManager;
import com.google.gerrit.server.account.AuthRequest;
import com.google.gerrit.server.account.AuthResult;
import com.google.gerrit.server.account.externalids.ExternalIdKeyFactory;
import com.google.gerrit.server.config.AuthConfig;
import com.google.gerrit.server.util.time.TimeUtil;
import com.google.inject.Inject;
import com.google.inject.Provider;
import com.google.inject.name.Named;
import com.google.inject.servlet.SessionScoped;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Optional;
import java.util.function.Function;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.eclipse.jgit.errors.ConfigInvalidException;

@SessionScoped
/* OAuth protocol implementation */
class OAuthSession {
  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final int MAX_RETURN_PATH_BYTES = 512;

  private final OAuthLoginStateStore logins;
  private final DynamicItem<WebSession> webSession;
  private final AccountManager accountManager;
  private final CanonicalWebUrl urlProvider;
  private final OAuthTokenCache tokenCache;
  private final ExternalIdKeyFactory externalIdKeyFactory;
  private final AuthRequest.Factory authRequestFactory;

  @Inject
  OAuthSession(
      DynamicItem<WebSession> webSession,
      AccountManager accountManager,
      CanonicalWebUrl urlProvider,
      OAuthTokenCache tokenCache,
      ExternalIdKeyFactory externalIdKeyFactory,
      AuthRequest.Factory authRequestFactory,
      AuthConfig authConfig,
      @Named(WebSessionSigningKeyModule.KEY) Provider<byte[]> signingKey) {
    this.webSession = webSession;
    this.accountManager = accountManager;
    this.urlProvider = urlProvider;
    this.tokenCache = tokenCache;
    this.externalIdKeyFactory = externalIdKeyFactory;
    this.authRequestFactory = authRequestFactory;
    this.logins = new OAuthLoginStateStore(authConfig, signingKey.get());
  }

  void start(
      HttpServletRequest request,
      HttpServletResponse response,
      OAuthServiceProvider oauth,
      @Nullable String providerId)
      throws IOException {
    Account.Id linkAccount = null;
    if (request.getParameter("link") != null) {
      if (!webSession.get().isSignedIn()) {
        failure(response, SC_FORBIDDEN);
        return;
      }
      linkAccount = webSession.get().getUser().getAccountId();
    }

    String state = randomToken();
    String verifier = oauth.usesPkce() ? randomToken() : null;
    StringBuilder url =
        new StringBuilder(oauth.getAuthorizationUrl()).append("&state=").append(state);
    if (verifier != null) {
      url.append("&code_challenge=")
          .append(codeChallenge(verifier))
          .append("&code_challenge_method=S256");
    }
    // Keep long return URLs from crowding other cookies out of the request header.
    String path = request.getRequestURI().substring(request.getContextPath().length());
    logins.save(
        request,
        response,
        new State(
            state,
            path.getBytes(UTF_8).length <= MAX_RETURN_PATH_BYTES ? path : null,
            verifier,
            providerId,
            linkAccount,
            TimeUtil.nowMs() + OAuthLoginStateStore.MAX_AGE.toMillis()));
    response.sendRedirect(url.toString());
  }

  void finish(
      HttpServletRequest request,
      HttpServletResponse response,
      Function<String, OAuthServiceProvider> resolveProvider)
      throws IOException {
    String state = singleParameter(request, "state");
    State login = state == null ? null : logins.take(request, response, state);
    String code = singleParameter(request, "code");
    if (login == null || code == null || request.getParameter("error") != null) {
      failure(response, SC_BAD_REQUEST);
      return;
    }
    if (login.linkAccount() != null
        && (!webSession.get().isSignedIn()
            || !login.linkAccount().equals(webSession.get().getUser().getAccountId()))) {
      failure(response, SC_FORBIDDEN);
      return;
    }
    OAuthServiceProvider oauth = resolveProvider.apply(login.providerId());
    if (oauth == null || oauth.usesPkce() != (login.codeVerifier() != null)) {
      failure(response, SC_BAD_REQUEST);
      return;
    }
    OAuthToken token;
    OAuthUserInfo user;
    try {
      token = oauth.getAccessToken(new OAuthVerifier(code, login.codeVerifier()));
      user = token != null ? oauth.getUserInfo(token) : null;
    } catch (IOException | RuntimeException e) {
      logger.atWarning().log(
          "OAuth provider failed during sign-in (%s)", e.getClass().getSimpleName());
      failure(response, SC_BAD_REQUEST);
      return;
    }
    if (user == null) {
      failure(response, HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    authenticateAndRedirect(request, response, login, token, user);
  }

  @Nullable
  private static String singleParameter(HttpServletRequest request, String name) {
    String[] values = request.getParameterValues(name);
    return values != null && values.length == 1 ? Strings.emptyToNull(values[0]) : null;
  }

  static void failure(HttpServletResponse response, int status) throws IOException {
    response.setStatus(status);
    response.setContentType("text/html; charset=UTF-8");
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Referrer-Policy", "no-referrer");
    response.setHeader(
        "Content-Security-Policy", "default-src 'none'; base-uri 'none'; frame-ancestors 'none'");
    response
        .getOutputStream()
        .write(
            """
            <!doctype html>
            <html lang="en">
            <meta charset="utf-8">
            <title>Gerrit sign-in failed</title>
            <h1>Gerrit sign-in failed</h1>
            <p>This sign-in attempt expired or could not be verified.</p>
            <p><a href="login/">Sign in again</a></p>
            </html>
            """
                .getBytes(UTF_8));
  }

  /** PKCE S256 challenge (RFC 7636 section 4.2): BASE64URL(SHA256(ASCII(code_verifier))). */
  private static String codeChallenge(String verifier) {
    return BaseEncoding.base64Url()
        .omitPadding()
        .encode(Hashing.sha256().hashString(verifier, US_ASCII).asBytes());
  }

  private void authenticateAndRedirect(
      HttpServletRequest req,
      HttpServletResponse rsp,
      State login,
      OAuthToken token,
      OAuthUserInfo user)
      throws IOException {
    AuthResult arsp;
    try {
      AuthRequest areq =
          authRequestFactory.create(externalIdKeyFactory.parse(user.getExternalId()));
      String claimedIdentifier = user.getClaimedIdentity();
      if (!Strings.isNullOrEmpty(claimedIdentifier)) {
        authenticateWithIdentityClaimedDuringHandshake(areq, claimedIdentifier, user);
      } else if (login.linkAccount() != null) {
        accountManager.link(login.linkAccount(), areq);
      }
      areq.setUserName(user.getUserName());
      areq.setEmailAddress(user.getEmailAddress());
      areq.setDisplayName(user.getDisplayName());
      arsp = accountManager.authenticate(areq);

      tokenCache.put(arsp.getAccountId(), token);
    } catch (AccountException | ConfigInvalidException | IOException | IllegalArgumentException e) {
      logger.atSevere().withCause(e).log("Unable to authenticate OAuth user");
      failure(rsp, SC_FORBIDDEN);
      return;
    }

    webSession.get().login(arsp, true);
    String base = urlProvider.get(req);
    rsp.sendRedirect((base.endsWith("/") ? base : base + "/") + returnPath(login.redirectToken()));
  }

  private static String returnPath(@Nullable String path) {
    String prefix = OAuthWebFilter.GERRIT_LOGIN + "/";
    if (path == null || !path.startsWith(prefix)) {
      return "";
    }
    try {
      String decoded = Url.decode(path.substring(prefix.length()));
      return CharMatcher.javaIsoControl().matchesAnyOf(decoded)
          ? ""
          : CharMatcher.anyOf("/\\").trimLeadingFrom(decoded);
    } catch (IllegalArgumentException malformedEncoding) {
      return "";
    }
  }

  private void authenticateWithIdentityClaimedDuringHandshake(
      AuthRequest req, String claimedIdentifier, OAuthUserInfo user)
      throws AccountException, IOException, ConfigInvalidException {
    Optional<Account.Id> claimedId = accountManager.lookup(claimedIdentifier);
    Optional<Account.Id> actualId = accountManager.lookup(user.getExternalId());
    if (claimedId.isPresent()) {
      if (actualId.isEmpty()) {
        accountManager.link(claimedId.get(), req);
      } else if (!claimedId.equals(actualId)) {
        throw new AccountException("OAuth accounts disagree over user identity");
      }
    }
  }

  void logout() {
    logins.clear();
    WebSession session = webSession.get();
    if (session.isSignedIn()) {
      tokenCache.remove(session.getUser().getAccountId());
    }
  }

  /** 43 unreserved characters, suitable for both state and PKCE (RFC 7636 section 4.1). */
  private static String randomToken() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return BaseEncoding.base64Url().omitPadding().encode(bytes);
  }
}
