// Copyright 2026 The WalGerrit Authors
// SPDX-License-Identifier: Apache-2.0

package com.google.gerrit.server.notedb;

import org.eclipse.jgit.errors.ConfigInvalidException;

/** Stands in for the fork's exception, which the Gerrit API these tests compile against lacks. */
public final class ChangeNotesParseException extends ConfigInvalidException {
  private static final long serialVersionUID = 1L;

  public ChangeNotesParseException(String message) {
    super(message);
  }
}
