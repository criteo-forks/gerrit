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

package com.google.gerrit.server.query.change;

import com.google.gerrit.server.query.change.OutputStreamQuery.OutputFormat;
import java.io.IOException;
import java.io.OutputStream;

/** Parsed built-in SSH query options. Both executors run the same query and formatter. */
public class SshChangeQuery {
  public String query;
  public OutputFormat format = OutputFormat.TEXT;
  public int start;
  public boolean noLimit;
  public boolean currentPatchSet;
  public boolean patchSets;
  public boolean approvals;
  public boolean comments;
  public boolean files;
  public boolean commitMessage;
  public boolean dependencies;
  public boolean allReviewers;
  public boolean submitRecords;

  public void execute(OutputStreamQuery processor, OutputStream out) throws IOException {
    processor.setOutput(out, format);
    processor.setStart(start);
    processor.setNoLimit(noLimit);
    processor.setIncludeCurrentPatchSet(currentPatchSet);
    processor.setIncludePatchSets(patchSets);
    processor.setIncludeApprovals(approvals);
    processor.setIncludeComments(comments);
    processor.setIncludeFiles(files);
    processor.setIncludeCommitMessage(commitMessage);
    processor.setIncludeDependencies(dependencies);
    processor.setIncludeAllReviewers(allReviewers);
    processor.setIncludeSubmitRecords(submitRecords);
    processor.query(query);
  }
}
