/**
 * @license
 * Copyright 2026 Google LLC
 * SPDX-License-Identifier: Apache-2.0
 */
import {getBaseUrl} from './url-util';

export const SIGNED_OUT_HOME = '/q/status:open+-is:wip';

const SIGNED_OUT_KEY = 'gerrit-signed-out';

export function rememberSignOut() {
  try {
    window.sessionStorage.setItem(SIGNED_OUT_KEY, 'true');
  } catch {
    // Ignore storage errors.
  }
}

export function forgetSignOut() {
  try {
    window.sessionStorage.removeItem(SIGNED_OUT_KEY);
  } catch {
    // Ignore storage errors.
  }
}

export function signedOutInThisTab(): boolean {
  try {
    return window.sessionStorage.getItem(SIGNED_OUT_KEY) !== null;
  } catch {
    return false;
  }
}

/** The login URL returning to `path`, or to `/` from the signed-out home. */
export function loginUrlReturningTo(path: string) {
  const target = path === SIGNED_OUT_HOME ? '/' : path;
  return `${getBaseUrl()}/login/${
    target === '/' ? '' : encodeURIComponent(target)
  }`;
}
