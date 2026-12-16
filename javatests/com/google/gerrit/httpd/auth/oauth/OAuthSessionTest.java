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

import static com.google.common.truth.Truth.assertThat;
import static com.google.gerrit.httpd.auth.oauth.OAuthLoginStateStore.LEGACY;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.io.BaseEncoding;
import com.google.gerrit.auth.oauth.OAuthTokenCache;
import com.google.gerrit.entities.Account;
import com.google.gerrit.extensions.auth.oauth.OAuthServiceProvider;
import com.google.gerrit.extensions.auth.oauth.OAuthToken;
import com.google.gerrit.extensions.auth.oauth.OAuthUserInfo;
import com.google.gerrit.extensions.auth.oauth.OAuthVerifier;
import com.google.gerrit.extensions.registration.DynamicItem;
import com.google.gerrit.extensions.registration.DynamicMap;
import com.google.gerrit.httpd.CanonicalWebUrl;
import com.google.gerrit.httpd.WebSession;
import com.google.gerrit.httpd.auth.oauth.OAuthLoginStateCodec.State;
import com.google.gerrit.server.IdentifiedUser;
import com.google.gerrit.server.account.AccountManager;
import com.google.gerrit.server.account.AuthRequest;
import com.google.gerrit.server.account.AuthResult;
import com.google.gerrit.server.account.externalids.ExternalIdKeyFactory;
import com.google.gerrit.server.config.AuthConfig;
import com.google.gerrit.util.http.testutil.FakeHttpServletRequest;
import com.google.gerrit.util.http.testutil.FakeHttpServletResponse;
import com.google.inject.Provider;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletResponse;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

@RunWith(MockitoJUnitRunner.class)
public class OAuthSessionTest {
  private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(UTF_8);
  private static final Account.Id ACCOUNT = Account.id(1000);

  @Mock private DynamicItem<WebSession> webSessionItem;
  @Mock private WebSession webSession;
  @Mock private AccountManager accountManager;
  @Mock private CanonicalWebUrl canonicalWebUrl;
  @Mock private OAuthTokenCache tokenCache;
  @Mock private AuthConfig authConfig;
  @Mock private DynamicMap<OAuthServiceProvider> services;
  @Mock private IdentifiedUser user;

  private final TreeMap<String, Provider<OAuthServiceProvider>> providers = new TreeMap<>();
  private final Map<String, String> jar = new LinkedHashMap<>();

  private ExternalIdKeyFactory extIdKeyFactory;
  private AuthRequest.Factory authRequestFactory;
  private FakeProvider provider;

  @Before
  public void setUp() throws Exception {
    extIdKeyFactory = new ExternalIdKeyFactory(new ExternalIdKeyFactory.ConfigImpl(authConfig));
    authRequestFactory = new AuthRequest.Factory(extIdKeyFactory);
    provider = new FakeProvider(true);
    providers.put("oidc", () -> provider);
    doReturn(new TreeSet<>(List.of("plugin"))).when(services).plugins();
    doReturn(providers).when(services).byPlugin("plugin");
  }

  @Test
  public void overlappingLoginsKeepTheirOwnVerifierAndReturnPathAcrossNodes() throws Exception {
    stubSuccessfulLogin();
    OAuthSession session = newSession(KEY);
    Started first = start(session, "dashboard");
    Started second = start(session, "plugins%2Fgitiles");
    assertThat(second.name()).isNotEqualTo(first.name());
    assertThat(second.state()).isNotEqualTo(first.state());
    assertThat(second.challenge()).isNotEqualTo(first.challenge());

    // Both starts see the same empty cookie jar.
    apply(first.response());
    apply(second.response());
    Response a = callback(newSession(KEY), first);
    assertThat(a.getHeader("Location")).isEqualTo("https://gerrit.example.com/dashboard");
    assertThat(challenge(provider.verifier.getCodeVerifier())).isEqualTo(first.challenge());
    assertThat(provider.verifier.getValue()).isEqualTo("the-code");
    apply(a);
    assertThat(jar.keySet()).containsExactly(second.name(), LEGACY);

    Response b = callback(session, second);
    assertThat(b.getHeader("Location")).isEqualTo("https://gerrit.example.com/plugins/gitiles");
    assertThat(challenge(provider.verifier.getCodeVerifier())).isEqualTo(second.challenge());
    apply(b);
    assertThat(jar).isEmpty();
    verify(webSession, times(2)).login(any(), eq(true));
  }

  @Test
  public void overlappingCallbacksInOneSessionKeepSeparateRedirects() throws Exception {
    stubSuccessfulLogin();
    OAuthSession session = newSession(KEY);
    Started first = start(session, "first");
    Started second = start(session, "second");
    apply(second.response());
    apply(first.response());
    AuthResult result = new AuthResult(ACCOUNT, extIdKeyFactory.create("gerrit", "johndoe"), false);
    // Finish the second login while the first is inside account authentication.
    doAnswer(
            invocation -> {
              Response nested = callback(session, second);
              assertThat(nested.getHeader("Location")).endsWith("/second");
              apply(nested);
              return result;
            })
        .doReturn(result)
        .when(accountManager)
        .authenticate(any());
    Response res = callback(session, first);
    assertThat(res.getHeader("Location")).endsWith("/first");
    apply(res);
    assertThat(jar).isEmpty();
  }

  @Test
  public void startingALoginPreservesAnExistingSingleCookieLogin() throws Exception {
    stubSuccessfulLogin();
    OAuthSession session = newSession(KEY);
    Started first = start(session, "first");
    apply(first.response());
    jar.remove(first.name());
    Started second = start(session, "second");
    apply(second.response());
    Response older = callback(session, first);
    assertThat(older.getHeader("Location")).endsWith("/first");
    apply(older);
    assertThat(callback(session, second).getHeader("Location")).endsWith("/second");
  }

  @Test
  public void replayCannotUseSessionOrAnotherPendingLogin() throws Exception {
    stubSuccessfulLogin();
    OAuthSession session = newSession(KEY);
    Started a = start(session, "first");
    apply(a.response());
    Started b = start(session, "second");
    apply(b.response());
    apply(callback(session, b));
    provider.verifier = null;
    Response replay = callback(session, b);
    assertFailure(replay);
    apply(replay);
    assertThat(callback(session, a).getHeader("Location")).endsWith("/first");
  }

  @Test
  public void invalidCookieCannotFallBackToSessionOrCompatibilityCopy() throws Exception {
    OAuthSession session = newSession(KEY);
    Started login = start(session, "dashboard");
    apply(login.response());
    assertFailure(callback(newSession(new byte[32]), login));
    jar.put(login.name(), "tampered");
    assertFailure(callback(session, login));
    jar.clear();
    assertFailure(callback(session, login));
    verify(accountManager, never()).authenticate(any());
  }

  @Test
  public void signedCookieMustMatchStateExpiryAndPkce() throws Exception {
    OAuthSession session = newSession(KEY);
    Started login = start(session, "dashboard");
    OAuthLoginStateCodec codec = new OAuthLoginStateCodec(KEY);
    for (State bad :
        List.of(
            new State("different", null, "verifier", null, null, Long.MAX_VALUE),
            new State(login.state(), null, "verifier", null, null, 1),
            new State(login.state(), null, null, null, null, Long.MAX_VALUE))) {
      jar.put(login.name(), codec.encode(bad));
      assertFailure(callback(session, login));
    }
  }

  @Test
  public void staleAndMalformedCallbacksHaveAFixedLocalRetryLink() throws Exception {
    OAuthSession session = newSession(KEY);
    Started login = start(session, "dashboard");
    apply(login.response());
    for (String query :
        List.of(
            "",
            "code=untrusted",
            "error=denied&error_description=untrusted",
            "code=untrusted&state=%3Cscript%3E&redirect=//untrusted",
            "code=untrusted&state=" + login.state() + "&state=other")) {
      Response res = callback(session, query);
      assertFailure(res);
      assertThat(res.cookies).isEmpty();
    }
    Response denied = callback(session, "error=untrusted&state=" + login.state());
    assertFailure(denied);
    apply(denied);
    assertThat(jar).isEmpty();
  }

  private void assertFailure(Response res) {
    assertThat(res.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(res.getHeader("Location")).isNull();
    assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(res.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
    assertThat(res.getHeader("Content-Type")).startsWith("text/html");
    assertThat(res.getActualBodyString()).contains("<a href=\"login/\">Sign in again</a>");
    assertThat(res.getActualBodyString()).doesNotContain("untrusted");
    assertThat(res.getActualBodyString()).doesNotContain("<script>");
    assertThat(provider.verifier).isNull();
  }

  @Test
  public void exchangeFailureConsumesOnlyItsOwnLogin() throws Exception {
    provider =
        new FakeProvider(true) {
          @Override
          public OAuthToken getAccessToken(OAuthVerifier v) {
            throw new IllegalStateException("untrusted");
          }
        };
    OAuthSession session = newSession(KEY);
    Started a = start(session, "one");
    Started b = start(session, "two");
    apply(a.response());
    apply(b.response());
    Response res = callback(session, a);
    assertFailure(res);
    apply(res);
    assertThat(jar.keySet()).containsExactly(b.name(), LEGACY);
    verify(accountManager, never()).authenticate(any());
  }

  @Test
  public void singleCookieReplicaCanStartOrFinishSso() throws Exception {
    stubSuccessfulLogin();
    Started login = start(newSession(KEY), "dashboard");
    apply(login.response());
    String value = jar.get(LEGACY);
    assertThat(value).isEqualTo(jar.remove(login.name()));
    Response wrong = callback(newSession(KEY), "code=the-code&state=wrong");
    assertFailure(wrong);
    assertThat(wrong.cookies).isEmpty();
    Response res = callback(newSession(KEY), login);
    assertThat(res.getHeader("Location")).endsWith("/dashboard");
    assertThat(challenge(provider.verifier.getCodeVerifier())).isEqualTo(login.challenge());
    apply(res);
    assertThat(jar).isEmpty();
  }

  @Test
  public void withoutAKeyOnlyTheInitiatingSessionCanConsumeEachLoginOnce() throws Exception {
    stubSuccessfulLogin();
    OAuthSession session = newSession(new byte[0]);
    Started first = start(session, "one");
    Started second = start(session, "two");
    assertThat(first.response().cookies).isEmpty();
    assertFailure(callback(newSession(new byte[0]), first));
    assertThat(callback(session, first).getHeader("Location")).endsWith("/one");
    assertThat(challenge(provider.verifier.getCodeVerifier())).isEqualTo(first.challenge());
    provider.verifier = null;
    assertFailure(callback(session, first));
    assertThat(callback(session, second).getHeader("Location")).endsWith("/two");
  }

  @Test
  public void providerAndLinkAccountBelongToTheirLogin() throws Exception {
    stubSuccessfulLogin();
    doReturn(true).when(webSession).isSignedIn();
    doReturn(user).when(webSession).getUser();
    doReturn(ACCOUNT).when(user).getAccountId();
    FakeProvider other = new FakeProvider(false);
    providers.put("other", () -> other);
    OAuthSession session = newSession(KEY);
    Started link = start(session, "settings", "provider=plugin_oidc&link");
    Started normal = start(session, "dashboard", "provider=plugin_other");
    assertThat(normal.challenge()).isNull();
    apply(link.response());
    apply(normal.response());
    Response res =
        callback(newSession(KEY), "code=ok&provider=plugin_oidc&link&state=" + normal.state());
    assertThat(res.getHeader("Location")).endsWith("/dashboard");
    assertThat(other.verifier.getCodeVerifier()).isNull();
    assertThat(provider.verifier).isNull();
    verify(accountManager, never()).link(any(), any(AuthRequest.class));
    assertThat(callback(session, link).getHeader("Location")).endsWith("/settings");
    verify(accountManager).link(eq(ACCOUNT), any(AuthRequest.class));
  }

  @Test
  public void linkDoesNotFollowAChangeOfAccount() throws Exception {
    doReturn(webSession).when(webSessionItem).get();
    doReturn(true).when(webSession).isSignedIn();
    doReturn(user).when(webSession).getUser();
    doReturn(ACCOUNT, Account.id(2000)).when(user).getAccountId();
    OAuthSession session = newSession(KEY);
    Started link = start(session, "settings", "link");
    apply(link.response());
    Response res = callback(session, link);
    assertThat(res.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    assertThat(res.getActualBodyString()).contains("Sign in again");
    assertThat(provider.verifier).isNull();
    verify(accountManager, never()).link(any(), any(AuthRequest.class));
  }

  @Test
  public void returnPathCannotChangeTheGerritOrigin() throws Exception {
    stubSuccessfulLogin();
    doReturn("https://gerrit.example.com").when(canonicalWebUrl).get(any());
    OAuthSession session = newSession(KEY);
    for (String path :
        List.of(
            "%2F%2Funtrusted",
            "%40untrusted", "%5C%5Cuntrusted", "%0D%0Auntrusted", "x".repeat(3000))) {
      Started login = start(session, path);
      apply(login.response());
      Response res = callback(session, login);
      assertThat(res.getHeader("Location")).startsWith("https://gerrit.example.com/");
      assertThat(res.getHeader("Location")).doesNotContain("\r");
      apply(res);
    }
  }

  @Test
  public void pendingCookiesAreShortLivedAndBounded() throws Exception {
    doReturn("/review").when(authConfig).getCookiePath();
    doReturn("example.com").when(authConfig).getCookieDomain();
    OAuthSession session = newSession(KEY);
    for (int i = 0; i < 10; i++) {
      Started login = start(session, "x".repeat(3000));
      apply(login.response());
      for (Cookie c : login.response().cookies) {
        assertThat(c.getMaxAge()).isAnyOf(0, 600);
        assertThat(c.getPath()).isEqualTo("/review");
        assertThat(c.getDomain()).isEqualTo("example.com");
        assertThat(c.getSecure()).isTrue();
        assertThat(c.isHttpOnly()).isTrue();
        assertThat(c.getValue().length()).isAtMost(1024);
      }
      assertThat(jar.size()).isAtMost(OAuthLoginStateStore.MAX_PENDING + 1);
    }
  }

  @Test
  public void logoutRemovesTheCurrentUsersTokenAndPendingSessionLogins() throws Exception {
    doReturn(webSession).when(webSessionItem).get();
    doReturn(true).when(webSession).isSignedIn();
    doReturn(user).when(webSession).getUser();
    doReturn(ACCOUNT).when(user).getAccountId();
    OAuthSession session = newSession(new byte[0]);
    Started pending = start(session, "dashboard");
    session.logout();
    verify(tokenCache).remove(ACCOUNT);
    assertFailure(callback(session, pending));
  }

  private void stubSuccessfulLogin() throws Exception {
    doReturn(webSession).when(webSessionItem).get();
    doReturn("https://gerrit.example.com/").when(canonicalWebUrl).get(any());
    doReturn(new AuthResult(ACCOUNT, extIdKeyFactory.create("gerrit", "johndoe"), false))
        .when(accountManager)
        .authenticate(any());
  }

  private OAuthSession newSession(byte[] key) {
    return new OAuthSession(
        webSessionItem,
        accountManager,
        canonicalWebUrl,
        tokenCache,
        extIdKeyFactory,
        authRequestFactory,
        authConfig,
        () -> key);
  }

  private record Started(String state, String challenge, String name, Response response) {}

  private Started start(OAuthSession session, String path) throws Exception {
    return start(session, path, "");
  }

  private Started start(OAuthSession session, String path, String query) throws Exception {
    FakeHttpServletRequest req =
        new FakeHttpServletRequest("gerrit.example.com", 443, "/review", "/login");
    req.setPathInfo("/" + path);
    req.setQueryString(query);
    Response res = process(session, req);
    assertThat(res.getStatus()).isEqualTo(HttpServletResponse.SC_FOUND);

    Map<String, String> params = new HashMap<>();
    for (String kv : Splitter.on('&').split(URI.create(res.getHeader("Location")).getRawQuery())) {
      List<String> p = Splitter.on('=').limit(2).splitToList(kv);
      params.put(p.get(0), URLDecoder.decode(p.get(1), UTF_8));
    }
    if (params.containsKey("code_challenge")) {
      assertThat(params).containsEntry("code_challenge_method", "S256");
      assertThat(params.get("code_challenge")).hasLength(43);
    }
    String name =
        res.cookies.stream()
            .filter(c -> c.getMaxAge() > 0 && !c.getName().equals(LEGACY))
            .map(Cookie::getName)
            .findFirst()
            .orElse(null);
    return new Started(params.get("state"), params.get("code_challenge"), name, res);
  }

  private Response callback(OAuthSession session, Started login) throws Exception {
    return callback(session, "code=the-code&state=" + URLEncoder.encode(login.state(), UTF_8));
  }

  private Response callback(OAuthSession session, String query) throws Exception {
    FakeHttpServletRequest req =
        new FakeHttpServletRequest("gerrit.example.com", 443, "/review", "/oauth");
    req.setPathInfo("");
    req.setQueryString(query);
    return process(session, req);
  }

  private Response process(OAuthSession session, FakeHttpServletRequest req) throws Exception {
    req.addHeader("Cookie", Joiner.on(';').withKeyValueSeparator("=").join(jar));
    OAuthWebFilter filter = new OAuthWebFilter(null, services, () -> session, null);
    filter.init(null);
    Response res = new Response();
    filter.doFilter(
        req,
        res,
        (request, response) -> {
          throw new AssertionError("Unexpected fallthrough");
        });
    return res;
  }

  private void apply(Response res) {
    for (Cookie c : res.cookies) {
      if (c.getMaxAge() == 0) {
        jar.remove(c.getName());
      } else {
        jar.put(c.getName(), c.getValue());
      }
    }
  }

  private static class Response extends FakeHttpServletResponse {
    final List<Cookie> cookies = new ArrayList<>();

    @Override
    public void addCookie(Cookie cookie) {
      cookies.add(cookie);
      super.addCookie(cookie);
    }
  }

  private static String challenge(String verifier) throws Exception {
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(US_ASCII));
    return BaseEncoding.base64Url().omitPadding().encode(digest);
  }

  private static class FakeProvider implements OAuthServiceProvider {
    private final boolean pkce;
    OAuthVerifier verifier;

    FakeProvider(boolean pkce) {
      this.pkce = pkce;
    }

    @Override
    public String getAuthorizationUrl() {
      return "https://idp.example.com/auth?client_id=gerrit";
    }

    @Override
    public boolean usesPkce() {
      return pkce;
    }

    @Override
    public OAuthToken getAccessToken(OAuthVerifier v) {
      verifier = v;
      return new OAuthToken("access", "Bearer", "{}");
    }

    @Override
    public OAuthUserInfo getUserInfo(OAuthToken token) {
      return new OAuthUserInfo("gerrit:johndoe", "johndoe", "j@example.com", "John Doe", null);
    }

    @Override
    public String getVersion() {
      return "2.0";
    }

    @Override
    public String getName() {
      return "Fake";
    }
  }
}
