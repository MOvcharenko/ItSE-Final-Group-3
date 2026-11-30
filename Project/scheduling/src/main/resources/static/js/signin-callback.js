// Exchanges the Core launch ticket or OIDC authorization code and returns to the app.

import { completeCoreSignIn, completeOidcSignIn } from './auth.js';
import { banner, el } from './dom.js';
import { landing } from './shell.js';

const root = document.getElementById('app');

async function run() {
  try {
    const params = new URLSearchParams(location.search);
    if (params.has('sso_ticket')) {
      history.replaceState(null, '', location.pathname);
      await completeCoreSignIn(params.get('sso_ticket'));
    } else {
      await completeOidcSignIn();
    }
    // Replace history so the back button does not return to this page with a spent code.
    location.replace('/');
  } catch (error) {
    document.title = 'Sign-in failed · Academic Scheduling';
    root.replaceChildren(landing('Sign-in did not complete',
      banner(error.message || 'Could not complete sign-in.'),
      el('p', { class: 'landing-note' },
        el('a', { href: '/' }, 'Return to sign-in'))));
  }
}

run();
