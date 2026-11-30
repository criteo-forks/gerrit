// Copyright 2026 The WalGerrit Authors
// SPDX-License-Identifier: Apache-2.0

package dev.walgerrit;

import com.google.common.base.Throwables;
import com.google.common.flogger.FluentLogger;
import com.google.gerrit.common.Nullable;
import com.google.gerrit.entities.Change;
import com.google.gerrit.entities.Project;
import com.google.gerrit.exceptions.StorageException;
import com.google.gerrit.metrics.Counter0;
import com.google.gerrit.metrics.Description;
import com.google.gerrit.metrics.MetricMaker;
import com.google.inject.Inject;
import com.google.inject.Singleton;

/**
 * The changes replay passes because their NoteDb notes do not parse.
 *
 * <p>Uses Gerrit's types and logger only, as {@link ChangeMergedReconstruction} needs.
 */
@Singleton
class UnparseableNotes {
  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  // Named, not imported: the Gerrit API this library compiles against lacks the fork's type.
  private static final String PARSE_FAILURE =
      "com.google.gerrit.server.notedb.ChangeNotesParseException";

  private final Counter0 passed;

  @Inject
  UnparseableNotes(MetricMaker metrics) {
    passed =
        metrics.newCounter(
            "walgerrit/index_events/unparseable_changes",
            new Description("Times replay passed a change whose NoteDb notes do not parse")
                .setCumulative());
  }

  /** Whether loading a change's notes failed because Gerrit's parser rejected them. */
  static boolean caused(StorageException failure) {
    return Throwables.getCausalChain(failure).stream()
        .anyMatch(cause -> cause.getClass().getName().equals(PARSE_FAILURE));
  }

  /**
   * Logs and counts a change that replay passes.
   *
   * @param project the change's project, or null when only its number is known
   * @param consequence what replay does without the notes, to end the log line
   */
  void passed(
      @Nullable Project.NameKey project,
      Change.Id change,
      String consequence,
      StorageException failure) {
    logger.atWarning().withCause(failure).log(
        "WalGerrit replay cannot parse the NoteDb notes of change %s%s; %s",
        change, project == null ? "" : " of " + project.get(), consequence);
    passed.increment();
  }
}
