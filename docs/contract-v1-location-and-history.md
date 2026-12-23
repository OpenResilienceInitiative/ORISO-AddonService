# Contract `oriso-addon/v1`: location and history of an app

Amendment proposal to ADR-034 ([#13](https://github.com/OpenResilienceInitiative/ORISO-AddonService/issues/13)).
Optional props: hosts before this amendment do not pass them, and apps that ignore them work as before.

An app keeps its inner view (an opened entry, a form, a tab) in the host's URL and browser history instead of its own state.
Back and forward move between its views, a reload keeps the view, a view can be linked, and the app's navigation entry leads to its main page.

## Props

```ts
interface AddonLocation {
  /** Relative to the app, without leading slash; '' is the app's main page. */
  path: string;
  /** The notification params the view was opened with (as the prop `params`); empty otherwise. */
  params: Record<string, string>;
}

location?: AddonLocation;
navigateApp?: (to: string, options?: { replace?: boolean }) => void;
```

- `location` and `navigateApp` come with the apps on their own page (`asker.navigation`, `consultant.navigation`) and in the side panel of a case (`consultant.session`, `consultant.session-menu`, `asker.session-menu`). Other slots (`consultant.asker-profile`, `registration.agency-finder`, `admin.page`) get neither.
- `navigateApp(to)` adds a history entry, `navigateApp(to, { replace: true })` replaces the current one. Going to the path already shown replaces as well.
- Back, forward, a link and a reload change `location`; the host passes the new one through `update`, so the app renders its view from `location.path` and keeps no copy of it. A bundle without `update` is unmounted and mounted again on every change.
- `navigate(to)` stays what it is: a host-wide navigation, e.g. into a case view.

## URL scheme

| Where | URL |
|---|---|
| Own page | `/addons/<addon>/<app>/<path>` |
| Side panel of a case | `<case view>?addon=<addon>/<app>/<slot>&addonPath=<path>` |

- The app's navigation entry leads to `/addons/<addon>/<app>`, the empty path: the app shows its main page, also when it is already mounted.
- Opening a panel from the case header or menu starts with the empty path. Closing the panel, opening another one or a channel (thread, supervision, team) drops `addonPath`.
- Notification actions (section 1 of [notifications, audit and calendar](contract-v1-notifications-audit-calendar.md)) add `addonParams=<k=v pairs>` to these URLs. The host takes them out of the URL at once and hands them over as `params`, and as `location.params` until the app calls `navigateApp`. An app that should keep the view across a reload turns the params into a path, e.g. `navigateApp('reminder/r-17', { replace: true })`.

## Paths

- At most 512 characters. One leading and one trailing slash are ignored.
- Segments separated by `/`; each matches `^[A-Za-z0-9_~-][A-Za-z0-9._~-]*$`. So no empty segment, no `.` or `..`, no scheme, query, fragment, percent-encoding or non-ASCII characters.
- `navigateApp` ignores a path it refuses (with a warning in the browser console). A refused path in the URL is shown as the main page (`path: ''`).
- The path is untrusted input: the person can edit the URL. The app checks that the objects it names exist and may be shown, and shows its main page (or a "not found" notice) otherwise. Ids belong in paths only if they are no personal data, as for notification params.

## Recommendations

- Derive the view from `location.path`; fall back to internal state when `location` is missing (older hosts), so the same code runs on both.
- Back buttons inside the app lead one level up with `navigateApp`. After saving or deleting, `replace` the form's entry, so back does not show the form again.
- Keep transient UI (an open dialog, a filter being typed) in state; use paths for views a person would go back to or link.

## Example

```js
export async function update(props) {
  render(props);
}

function App({ location, navigateApp }) {
  const [own, setOwn] = React.useState('');
  const path = location ? location.path : own;
  const go = location && navigateApp ? navigateApp : setOwn;
  const [page, id] = path.split('/');
  if (page === 'entry' && id) {
    return <Entry id={id} onBack={() => go('')} />;
  }
  return <List onOpen={(entryId) => go(`entry/${entryId}`)} />;
}
```
