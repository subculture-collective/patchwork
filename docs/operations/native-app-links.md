# App links

A link such as `https://<web address>/places/<id>` can open in the phone app instead of the
browser (#301). The phone only allows this after it has read a file on the web address that
names the app. **No environment has these files yet**: the values below do not exist until the
apps have their final identifiers and signing keys. Until then both addresses answer 404 and
links open in the browser.

Only three kinds of links open in the app: a listing (`/places/<id>`), a request
(`/requests/view?uri=…`) and a group (`/groups?group=…`). They only open a screen. What is
private still needs the member's session.

## Settings

Set these in the environment of the API. They are public, not secrets. Changing them needs a
restart of the API but no new image.

| Setting | Value |
| --- | --- |
| `API_NATIVE_ANDROID_APP_ID` | Application ID of the released Android app |
| `API_NATIVE_ANDROID_CERT_SHA256` | SHA-256 fingerprint of the certificate that signs the installed app, in capitals with colons. With Play App Signing this is Google's certificate, in Play Console under app signing. Separate several with commas. |
| `API_NATIVE_IOS_TEAM_ID` | Ten-character Apple team ID |
| `API_NATIVE_IOS_BUNDLE_ID` | Bundle ID of the released iOS app |

Set each pair or neither. With one value missing or malformed the API does not start, and the
message names the setting. A certificate listed here lets every app signed with it claim the
links, so list only release certificates in production.

The web image passes `/.well-known/assetlinks.json` and
`/.well-known/apple-app-site-association` on to the API.

The apps need the web address too. Android takes it from `patchworkWebOrigin` when it is
built; see the [Android README](../../apps/android/README.md#notifications-and-links). The iPhone app
needs `PATCHWORK_LINK_HOST`, the host of its `PATCHWORK_WEB_ORIGIN`, together with
`PATCHWORK_PUSH_ENVIRONMENT`. Without them it claims no address; see the
[iOS README](../../apps/ios/README.md#notifications-and-links). Its App ID needs Associated Domains
and Push Notifications in the Apple developer account.

## Check

1. Ask for both files. Each must answer 200 without a redirect, with `content-type: application/json`:

   ```sh
   curl -sSi https://<web address>/.well-known/assetlinks.json
   curl -sSi https://<web address>/.well-known/apple-app-site-association
   ```

2. Android: install the release build, wait a minute, and run
   `adb shell pm get-app-links <application ID>`. The web address must say `verified`.
   Then tap a listing link in another app. `pm verify-app-links --re-verify <application ID>`
   asks again.
3. iOS: check that the signed app claims the address, with
   `codesign -d --entitlements - <path to Patchwork.app>`. It must list
   `applinks:<web address>`. Then install the build and tap a listing, a request and a group
   link in Notes, with the app stopped, in the background and open. Typing the address in Safari
   is no test: iOS stays in the browser then. Apple's servers keep a copy of the file, so a change
   can take a day to arrive.
4. Tap a link to another page, such as `/map`. It must open in the browser.

To turn links off, empty the pair and restart the API. Phones that already checked the
address can keep opening links in the app until they check again.
