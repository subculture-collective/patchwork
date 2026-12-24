import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';

const read = path => readFileSync(path, 'utf8');
const collect = root => {
    const paths = [];
    for (const entry of readdirSync(root)) {
        const path = join(root, entry);
        if (statSync(path).isDirectory()) paths.push(...collect(path));
        else paths.push(path);
    }
    return paths;
};

const durableRoots = [
    'services/api/src/db/migrations',
    'services/indexer/src/migrations',
    'services/moderation-worker/src/migrations',
    'packages/at-lexicons/src/lexicons',
];
const durableFiles = durableRoots.flatMap(collect).concat([
    'services/api/src/account-privacy-service.ts',
    'services/api/src/authoring-receipts.ts',
    'services/api/src/coordination-service.ts',
    'scripts/backup-postgres.sh',
    'scripts/restore-postgres.sh',
]);
const forbiddenDurableField =
    /\b(exact_?location|peer_?location|location_?session_?id|personal_?exact_?(latitude|longitude|coordinates?))\b/i;
const findings = [];

for (const path of durableFiles) {
    const match = forbiddenDurableField.exec(read(path));
    if (match) {
        findings.push(
            `${relative('.', path)} contains forbidden durable field ${match[0]}`,
        );
    }
}

const serviceSource = read(
    'services/api/src/exact-location-signal-service.ts',
);
const handlerSource = read(
    'services/api/src/http/exact-location-signal-handler.ts',
);
if (/\bconsole\.(log|info|warn|error|debug)\b/.test(serviceSource)) {
    findings.push('exact-location signal service contains a logging call');
}
if (/\bconsole\.(log|info|warn|error|debug)\b/.test(handlerSource)) {
    findings.push('exact-location HTTP handler contains a logging call');
}

const apiIndex = read('services/api/src/index.ts');
for (const call of apiIndex.match(
    /console\.(?:log|info|warn|error|debug)\([\s\S]{0,600}?\);/g,
) ?? []) {
    if (
        /location_signal/i.test(call) &&
        /(sessionId|connectionId|participantProof|expectedPeerProof|payload)/i.test(
            call,
        )
    ) {
        findings.push(
            'location signal operational log includes an ephemeral identifier or payload',
        );
    }
}

const exportSource = read('services/api/src/account-privacy-service.ts');
if (
    /(ExactLocationSignalService|\/location\/session|locationSignalSession)/i.test(
        exportSource,
    )
) {
    findings.push('account export references ephemeral location state');
}

// The Android app holds proofs, relay credentials, connection details and
// locations in memory only (ADR-0007). Its one package for them may not touch
// anything that stores, logs, copies or passes on what it holds.
const androidRoot =
    'apps/android/app/src/main/java/org/example/patchwork/shell';
const androidLocation = join(androidRoot, 'location');
const androidForbidden = {
    log: /\b(Log|Timber|println?|printStackTrace|System\s*\.\s*(out|err))\b/,
    store: /\b(\w*SharedPreferences|\w*DataStore\w*|SQLite\w*|RoomDatabase|ContentValues|ProtectedFile|Keystore\w*|File|\w+OutputStream|\w*[wW]riter|openFileOutput|(write|append)(Text|Bytes)|\w*(cache|files|data)Dir|\w*FilesDir)\b/,
    save:
        /\b(rememberSaveable|SavedState\w*|Bundle|Parcel\w*)\b/,
    'pass on':
        /\b(Intent|PendingIntent|Uri|\w*UriHandler|openUri|startActivity\w*|ACTION_\w+|\w*Clipboard\w*|SelectionContainer|Notification\w*|WorkManager)\b/,
    // Only a position taken after the person's press may be sent.
    'mix old positions into': /\b(getLastKnownLocation|getCurrentLocation)\b/,
};
const withoutComments = source =>
    source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|\s)\/\/.*$/gm, '$1');
const androidFiles = collect(androidRoot).filter(path => path.endsWith('.kt'));
const androidLocationFiles = androidFiles.filter(path =>
    path.startsWith(androidLocation),
);
if (androidLocationFiles.length === 0) {
    findings.push(`${androidLocation} has no sources to check`);
}
for (const path of androidLocationFiles) {
    const source = withoutComments(read(path));
    for (const [what, pattern] of Object.entries(androidForbidden)) {
        const match = pattern.exec(source);
        if (match) {
            findings.push(`${path} could ${what} what it holds: ${match[0]}`);
        }
    }
    for (const [, policy] of source.matchAll(/IceTransportsType\.(\w+)/g)) {
        if (policy !== 'RELAY') {
            findings.push(`${path} allows a direct connection: ${policy}`);
        }
    }
}
for (const path of androidFiles) {
    const source = withoutComments(read(path));
    // The library's package, not the word: the About screen names its license.
    if (/\borg\.webrtc\b/.test(source) && !path.endsWith('location/WebRtcPeer.kt')) {
        findings.push(`${path} uses WebRTC outside its adapter`);
    }
    // The inbox opens the screen. Nothing else needs what the package holds.
    if (
        /\bshell\.location\b/.test(source) &&
        !androidLocationFiles.includes(path) &&
        !path.startsWith(join(androidRoot, 'inbox'))
    ) {
        findings.push(`${path} uses the exact-location package`);
    }
    // Search and travel ask for the approximate position only.
    if (
        /\bACCESS_FINE_LOCATION\b/.test(source) &&
        !androidLocationFiles.includes(path)
    ) {
        findings.push(`${path} uses the precise-location permission`);
    }
}
// The location screen may open the phone's settings for this app. The Intent for
// that lives outside the package, in a function that takes nothing, so the
// package itself still cannot make one.
const androidSettings = join(androidRoot, 'ui/AppSettings.kt');
const settingsSource = withoutComments(read(androidSettings));
if (
    (settingsSource.match(/\bfun\b/g) ?? []).length !== 1 ||
    !/\bfun Activity\.openAppSettings\(\)/.test(settingsSource) ||
    (settingsSource.match(/\bIntent\(/g) ?? []).length !== 1 ||
    !settingsSource.includes(
        'Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))',
    ) ||
    /\b(putExtra\w*|\w*[eE]xtras?|clipData|ClipData)\b/.test(settingsSource)
) {
    findings.push(
        `${androidSettings} may only open this app's settings page, with the package name and nothing else`,
    );
}
const androidManifest = read('apps/android/app/src/main/AndroidManifest.xml');
const manifestMatch =
    /ACCESS_BACKGROUND_LOCATION|FOREGROUND_SERVICE_LOCATION|foregroundServiceType="[^"]*location/.exec(
        androidManifest,
    );
if (manifestMatch) {
    findings.push(
        `the Android app could read the position in the background: ${manifestMatch[0]}`,
    );
}
if (
    !/iceTransportsType\s*=\s*PeerConnection\.IceTransportsType\.RELAY\b/.test(
        withoutComments(read(join(androidLocation, 'WebRtcPeer.kt'))),
    )
) {
    findings.push('the Android app does not limit WebRTC to the relay');
}

if (findings.length > 0) {
    throw new Error(
        `Exact-location absence check failed:\n${findings.join('\n')}`,
    );
}

console.log(
    `Exact-location absence check passed (${durableFiles.length} durable schema/export/backup surfaces, HTTP logging and ${androidLocationFiles.length} Android sources).`,
);
