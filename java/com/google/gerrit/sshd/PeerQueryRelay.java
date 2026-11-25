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

package com.google.gerrit.sshd;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gerrit.entities.Account;
import com.google.gerrit.server.PeerGitStream;
import com.google.gerrit.server.WriteEligibility;
import com.google.gerrit.server.WriteForwarding;
import com.google.gerrit.server.WriteForwarding.Peer;
import com.google.gerrit.server.config.ThreadSettingsConfig;
import com.google.gerrit.server.query.change.OutputStreamQuery;
import com.google.gerrit.server.query.change.SshChangeQuery;
import com.google.gerrit.sshd.BaseCommand.UnloggedFailure;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import javax.net.ssl.HttpsURLConnection;

/** Relays only a parsed change query. A local retry is safe until output starts. */
@Singleton
public final class PeerQueryRelay {
  private final WriteForwarding forwarding;
  private final Semaphore permits;

  @Inject
  PeerQueryRelay(WriteForwarding forwarding, ThreadSettingsConfig threads) {
    this.forwarding = forwarding;
    permits = new Semaphore(Math.max(1, threads.getSshdThreads() / 4));
  }

  public boolean query(
      SshChangeQuery query, Account.Id account, SocketAddress from, OutputStream out)
      throws IOException, UnloggedFailure {
    if (!forwarding.canRelaySearch()
        || !(from instanceof InetSocketAddress address)
        || address.isUnresolved()) {
      return false;
    }
    Optional<Peer> target = forwarding.preferredPeer(WriteEligibility.CLUSTER_KEY);
    if (target.isEmpty()) {
      forwarding.count("ssh_query", "local");
      return false;
    }
    byte[] body = OutputStreamQuery.GSON.toJson(query).getBytes(UTF_8);
    if (body.length > WriteForwarding.MAX_SSH_QUERY_BYTES) {
      return false;
    }
    if (!permits.tryAcquire()) {
      forwarding.count("ssh_query", "busy");
      return false;
    }
    Peer peer = target.get();
    HttpsURLConnection connection = null;
    boolean started = false;
    try {
      connection =
          (HttpsURLConnection)
              URI.create(
                      "https://"
                          + peer.httpAuthority()
                          + forwarding.contextPath()
                          + WriteForwarding.SSH_QUERY_PATH)
                  .toURL()
                  .openConnection(Proxy.NO_PROXY);
      connection.setSSLSocketFactory(forwarding.tls().getSocketFactory());
      connection.setHostnameVerifier((host, session) -> true);
      connection.setConnectTimeout(2000);
      connection.setReadTimeout(WriteForwarding.QUERY_TIMEOUT_MILLIS);
      connection.setInstanceFollowRedirects(false);
      connection.setUseCaches(false);
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(body.length);
      connection.setRequestProperty("Content-Type", WriteForwarding.SSH_QUERY_TYPE);
      connection.setRequestProperty("Connection", "close");
      connection.setRequestProperty(WriteForwarding.FORWARDED_HEADER, peer.name());
      connection.setRequestProperty(
          WriteForwarding.ACCOUNT_HEADER, Integer.toString(account.get()));
      connection.setRequestProperty(
          WriteForwarding.ADDRESS_HEADER, address.getAddress().getHostAddress());
      try (OutputStream toPeer = connection.getOutputStream()) {
        toPeer.write(body);
      }
      int status = connection.getResponseCode();
      String refusal = connection.getHeaderField(WriteForwarding.REFUSED_HEADER);
      if (WriteForwarding.executedAtEntry(refusal) || (refusal == null && status == 503)) {
        forwarding.count("ssh_query", "fallback");
        return false;
      }
      if (refusal != null
          || status != 200
          || !WriteForwarding.SSH_RESULT_TYPE.equals(connection.getContentType())) {
        forwarding.count("ssh_query", "failed");
        throw new UnloggedFailure(1, "fatal: peer refused query (HTTP " + status + ")");
      }
      try (var answer = new DataInputStream(connection.getInputStream())) {
        byte[] buffer = new byte[PeerGitStream.MAX_FRAME];
        int length;
        while ((length = answer.readInt()) != 0) {
          if (length < 0 || length > buffer.length) {
            throw new IOException("Invalid peer query frame");
          }
          answer.readFully(buffer, 0, length);
          started = true;
          out.write(buffer, 0, length);
        }
        if (answer.readUnsignedByte() != 0 || !started) {
          throw new IOException("Incomplete peer query result");
        }
      }
      out.flush();
      forwarding.count("ssh_query", "forwarded");
      return true;
    } catch (IOException e) {
      if (started) {
        forwarding.count("ssh_query", "failed");
        throw e;
      }
      forwarding.count("ssh_query", "fallback");
      return false;
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
      permits.release();
    }
  }
}
