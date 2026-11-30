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

package com.google.gerrit.server.notedb;

import org.eclipse.jgit.errors.ConfigInvalidException;

/**
 * The NoteDb commits of a change do not parse.
 *
 * <p>Tells a change with malformed metadata from the other failures to load its notes, such as a
 * repository that cannot be opened.
 */
public final class ChangeNotesParseException extends ConfigInvalidException {
  private static final long serialVersionUID = 1L;

  ChangeNotesParseException(ConfigInvalidException cause) {
    super(cause.getMessage(), cause);
  }
}
