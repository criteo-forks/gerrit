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
package com.google.gerrit.sshd;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gerrit.common.Nullable;
import com.google.gerrit.entities.Account;
import com.google.gerrit.extensions.restapi.Url;
import com.google.gerrit.server.PeerGitStream;
import com.google.gerrit.server.WriteEligibility;
import com.google.gerrit.server.WriteForwarding;
import com.google.gerrit.server.WriteForwarding.Peer;
import com.google.gerrit.server.change.SshReview;
import com.google.gerrit.sshd.BaseCommand.Failure;
import com.google.gerrit.sshd.BaseCommand.RelayedExit;
import com.google.gerrit.sshd.BaseCommand.UnloggedFailure;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocket;
import org.apache.http.Header;
import org.apache.http.HttpException;
import org.apache.http.HttpResponse;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.InputStreamEntity;
import org.apache.http.impl.DefaultBHttpClientConnection;
import org.apache.http.message.BasicHttpEntityEnclosingRequest;

/** Relays native receive-packs and parsed reviews over the peer HTTPS connector. */
@Singleton
public final class PeerRelay {
  static final String NOT_APPLIED =
      "The peer stopped answering before receiving client input. Nothing was written. Please"
          + " retry.";
  static final String AMBIGUOUS =
      "The peer stopped answering. The push may or may not have been applied. Fetch before you push"
          + " again.";
  static final String AMBIGUOUS_REVIEW =
      "The peer stopped answering. The review may or may not have been applied. Check the change"
          + " before you retry.";

  /** The transport label of reviews. */
  public static final String REVIEW = "ssh_review";

  private static final int REPLY_TIMEOUT_MILLIS = 15 * 60 * 1000;

  private final WriteForwarding forwarding;
  private final Map<ThreadPoolExecutor, AtomicInteger> outgoing = new ConcurrentHashMap<>();

  @Inject
  PeerRelay(WriteForwarding forwarding) {
    this.forwarding = forwarding;
  }

  /** Whether this node hands writes over at all. */
  public boolean active() {
    return forwarding.active();
  }

  /** Counts a write command that is executed here, and why it may not be handed over. */
  public void ineligible(String transport, String reason) {
    forwarding.ineligible(transport, reason);
  }

  public boolean receivePack(
      String project,
      Account.Id account,
      SocketAddress from,
      ThreadPoolExecutor pool,
      InputStream in,
      OutputStream out,
      OutputStream err)
      throws IOException, Failure {
    Optional<Peer> target = forwarding.preferredPeer(WriteEligibility.CLUSTER_KEY);
    if (target.isEmpty()) {
      forwarding.count("ssh", "local");
      return false;
    }
    if (!(from instanceof InetSocketAddress client) || client.isUnresolved()) {
      forwarding.ineligible("ssh", "unforwardable");
      return false;
    }
    AtomicInteger count = admit("ssh", pool);
    if (count == null) {
      return false;
    }
    try {
      return relay(target.get(), project, account, client, in, out, err);
    } finally {
      count.decrementAndGet();
    }
  }

  /**
   * Applies reviews on the preferred executor and writes failures to {@code err}.
   *
   * @return whether all succeeded, or empty to run locally (nothing was written)
   */
  public Optional<Boolean> review(
      SshReview review,
      Account.Id account,
      SocketAddress from,
      ThreadPoolExecutor pool,
      OutputStream err)
      throws IOException, UnloggedFailure {
    Optional<Peer> target = forwarding.preferredPeer(WriteEligibility.CLUSTER_KEY);
    if (target.isEmpty()) {
      forwarding.count(REVIEW, "local");
      return Optional.empty();
    }
    if (!(from instanceof InetSocketAddress client) || client.isUnresolved()) {
      forwarding.ineligible(REVIEW, "unforwardable");
      return Optional.empty();
    }
    byte[] body = SshReview.GSON.toJson(review).getBytes(UTF_8);
    if (body.length > WriteForwarding.MAX_SSH_REVIEW_BYTES) {
      forwarding.ineligible(REVIEW, "body");
      return Optional.empty();
    }
    AtomicInteger count = admit(REVIEW, pool);
    if (count == null) {
      return Optional.empty();
    }
    ByteArrayOutputStream failures = new ByteArrayOutputStream();
    try {
      return relayReview(target.get(), body, account, client, failures);
    } finally {
      count.decrementAndGet();
      failures.writeTo(err);
    }
  }

  /** Takes one of the pool's hand-over permits; null when none is left. */
  @Nullable
  private AtomicInteger admit(String transport, ThreadPoolExecutor pool) {
    AtomicInteger count = outgoing.computeIfAbsent(pool, unused -> new AtomicInteger());
    if (count.incrementAndGet() > pool.getCorePoolSize() / 2) {
      count.decrementAndGet();
      forwarding.count(transport, "busy");
      return null;
    }
    return count;
  }

  private Optional<Boolean> relayReview(
      Peer peer, byte[] body, Account.Id account, InetSocketAddress from, OutputStream failures)
      throws UnloggedFailure {
    boolean sent = false;
    try (SSLSocket socket = (SSLSocket) forwarding.tls().getSocketFactory().createSocket();
        var connection = new DefaultBHttpClientConnection(PeerGitStream.MAX_FRAME)) {
      connect(socket, connection, peer);
      var request =
          post(
              peer,
              WriteForwarding.SSH_REVIEW_PATH,
              WriteForwarding.SSH_REVIEW_TYPE,
              account,
              from);
      request.setHeader("Content-Length", Integer.toString(body.length));
      request.setHeader("Expect", "100-continue");
      request.setEntity(new ByteArrayEntity(body));
      connection.sendRequestHeader(request);
      connection.flush();
      HttpResponse answer = connection.receiveResponseHeader();
      int status = answer.getStatusLine().getStatusCode();
      if (status == 100) {
        sent = true;
        connection.sendRequestEntity(request);
        connection.flush();
        socket.setSoTimeout(REPLY_TIMEOUT_MILLIS);
        answer = connection.receiveResponseHeader();
        status = answer.getStatusLine().getStatusCode();
      }
      // Any non-200 status means the peer wrote nothing.
      if (status == 503) {
        forwarding.count(REVIEW, "fallback");
        return Optional.empty();
      }
      if (refused(answer, peer, REVIEW, "review")) {
        return Optional.empty();
      }
      if (status != 200 || !hasType(answer, WriteForwarding.SSH_REVIEW_RESULT_TYPE)) {
        forwarding.count(REVIEW, "failed");
        throw new UnloggedFailure(1, "fatal: peer refused review (HTTP " + status + ")");
      }
      connection.receiveResponseEntity(answer);
      var reply = new DataInputStream(answer.getEntity().getContent());
      byte[] buffer = new byte[PeerGitStream.MAX_FRAME];
      int frame;
      while ((frame = reply.readInt()) != 0) {
        if (frame > 0 || frame < -buffer.length) {
          throw new IOException("Invalid peer review frame");
        }
        reply.readFully(buffer, 0, -frame);
        failures.write(buffer, 0, -frame);
      }
      boolean ok = reply.readUnsignedByte() == 0;
      forwarding.count(REVIEW, "forwarded");
      return Optional.of(ok);
    } catch (IOException | HttpException failure) {
      forwarding.failed(peer);
      if (!sent) {
        forwarding.count(REVIEW, "fallback");
        return Optional.empty();
      }
      forwarding.count(REVIEW, "failed");
      throw new UnloggedFailure(1, AMBIGUOUS_REVIEW, failure);
    }
  }

  private static void connect(SSLSocket socket, DefaultBHttpClientConnection connection, Peer peer)
      throws IOException {
    socket.connect(new InetSocketAddress(peer.host(), peer.httpPort()), 2000);
    socket.setSoTimeout(5000);
    socket.setEnabledProtocols(new String[] {"TLSv1.3"});
    socket.startHandshake();
    connection.bind(socket);
  }

  private BasicHttpEntityEnclosingRequest post(
      Peer peer, String path, String type, Account.Id account, InetSocketAddress from) {
    var request = new BasicHttpEntityEnclosingRequest("POST", forwarding.contextPath() + path);
    request.setHeader("Host", peer.httpAuthority());
    request.setHeader("Connection", "close");
    request.setHeader("Content-Type", type);
    request.setHeader(WriteForwarding.FORWARDED_HEADER, peer.name());
    request.setHeader(WriteForwarding.ACCOUNT_HEADER, Integer.toString(account.get()));
    request.setHeader(WriteForwarding.ADDRESS_HEADER, from.getAddress().getHostAddress());
    return request;
  }

  /**
   * Whether the peer refused and this node must execute the {@code operation}.
   *
   * @throws UnloggedFailure after a denial or an unknown refusal, which stands
   */
  private boolean refused(HttpResponse answer, Peer peer, String transport, String operation)
      throws UnloggedFailure {
    Header refused = answer.getFirstHeader(WriteForwarding.REFUSED_HEADER);
    if (refused == null) {
      return false;
    }
    String reason = refused.getValue();
    if (!WriteForwarding.executedAtEntry(reason)) {
      boolean denial = WriteForwarding.denial(reason);
      forwarding.count(transport, denial ? "denied" : "failed");
      throw new UnloggedFailure(
          1,
          "fatal: server "
              + peer.name()
              + (denial
                  ? " does not accept this " + operation + " for your account"
                  : " refused this " + operation));
    }
    if ("unavailable".equals(reason)) {
      forwarding.failed(peer);
    }
    forwarding.count(transport, "refused");
    return true;
  }

  private static boolean hasType(HttpResponse answer, String type) {
    Header header = answer.getFirstHeader("Content-Type");
    return header != null && type.equals(header.getValue());
  }

  private boolean relay(
      Peer peer,
      String project,
      Account.Id account,
      InetSocketAddress from,
      InputStream in,
      OutputStream out,
      OutputStream err)
      throws IOException, Failure {
    AtomicBoolean consumed = new AtomicBoolean();
    boolean started = false;
    Thread pump = null;
    try (SSLSocket socket = (SSLSocket) forwarding.tls().getSocketFactory().createSocket();
        var connection = new DefaultBHttpClientConnection(PeerGitStream.MAX_FRAME)) {
      connect(socket, connection, peer);
      var request =
          post(
              peer,
              "/a/" + Url.encode(project) + "/git-receive-pack",
              "application/x-git-receive-pack-request",
              account,
              from);
      request.setHeader("Transfer-Encoding", "chunked");
      request.setHeader(WriteForwarding.NATIVE_HEADER, "1");
      request.setEntity(
          new InputStreamEntity(in, -1) {
            @Override
            public void writeTo(OutputStream dst) throws IOException {
              byte[] buffer = new byte[PeerGitStream.MAX_FRAME];
              int n;
              while ((n = in.read(buffer)) >= 0) {
                if (n > 0) {
                  consumed.set(true);
                  dst.write(buffer, 0, n);
                  dst.flush();
                }
              }
            }
          });
      connection.sendRequestHeader(request);
      connection.flush();
      HttpResponse answer = connection.receiveResponseHeader();
      if (answer.getStatusLine().getStatusCode() == 503) {
        forwarding.count("ssh", "fallback");
        return false;
      }
      // The peer has not read any client input.
      if (refused(answer, peer, "ssh", "push")) {
        return false;
      }
      if (answer.getStatusLine().getStatusCode() != 200
          || !hasType(answer, WriteForwarding.NATIVE_TYPE)) {
        forwarding.count("ssh", "forwarded");
        throw new UnloggedFailure(
            1,
            "fatal: push not permitted or unavailable on peer ("
                + answer.getStatusLine().getStatusCode()
                + ")");
      }
      connection.receiveResponseEntity(answer);
      socket.setSoTimeout(REPLY_TIMEOUT_MILLIS);
      var reply = new DataInputStream(answer.getEntity().getContent());
      byte[] buffer = new byte[PeerGitStream.MAX_FRAME];
      while (true) {
        int frame = reply.readInt();
        if (frame == 0) {
          int status = reply.readUnsignedByte();
          forwarding.count("ssh", "forwarded");
          if (status != 0) {
            throw new RelayedExit(status);
          }
          return true;
        }
        if (frame < -buffer.length || frame > buffer.length) {
          throw new IOException("Invalid peer receive-pack frame");
        }
        int n = Math.abs(frame);
        reply.readFully(buffer, 0, n);
        started = true;
        OutputStream dst = frame < 0 ? err : out;
        dst.write(buffer, 0, n);
        dst.flush();
        if (frame > 0 && pump == null) {
          pump =
              Thread.ofVirtual()
                  .name("PeerReceivePack-input")
                  .start(
                      () -> {
                        try {
                          connection.sendRequestEntity(request);
                          connection.flush();
                        } catch (IOException | HttpException failure) {
                          try {
                            socket.close();
                          } catch (IOException ignored) {
                            // Closing the socket wakes the response reader.
                          }
                        }
                      });
        }
      }
    } catch (IOException | HttpException failure) {
      forwarding.failed(peer);
      if (!started) {
        forwarding.count("ssh", "fallback");
        return false;
      }
      forwarding.count("ssh", "failed");
      throw new UnloggedFailure(1, consumed.get() ? AMBIGUOUS : NOT_APPLIED, failure);
    } finally {
      if (pump != null) {
        pump.interrupt();
        try {
          in.close();
        } catch (IOException ignored) {
          // The response reader has already determined the result of the push.
        }
      }
    }
  }
}
