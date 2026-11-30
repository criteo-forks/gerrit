// Copyright 2026 The WalGerrit Authors
// SPDX-License-Identifier: Apache-2.0

package com.google.gerrit.server.util;

import com.google.gerrit.server.InternalUser;

/** Lets WalGerrit's tests open a request context, whose constructor is package-private. */
public class TestRequestContexts {
  public static OneOffRequestContext internal() {
    return new OneOffRequestContext(InternalUser::new, new ThreadLocalRequestContext(), null);
  }

  private TestRequestContexts() {}
}
