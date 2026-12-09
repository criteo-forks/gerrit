/**
 * @license
 * Copyright 2026 Google LLC
 * SPDX-License-Identifier: Apache-2.0
 */
import '../test/common-test-setup';
import {assert} from '@open-wc/testing';
import {loginUrlReturningTo, SIGNED_OUT_HOME} from './sign-out-util';

suite('sign-out-util tests', () => {
  test('a login returns to the page, or to the dashboard from the signed-out home', () => {
    assert.equal(
      loginUrlReturningTo('/c/project/+/12?tab=checks'),
      '/login/%2Fc%2Fproject%2F%2B%2F12%3Ftab%3Dchecks'
    );
    assert.equal(loginUrlReturningTo(SIGNED_OUT_HOME), '/login/');
  });
});
