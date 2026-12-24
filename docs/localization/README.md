# Localization of the iOS and Android apps

Both apps come with English and Spanish. The copy is part of the app, so it works
offline and no translation service is involved. What members and public sources
write stays in the language they wrote it in.

[iOS localization](ios.md) and [Android localization](android.md) explain where the
copy is, how to use it in code, the checks and the exchange with a translator.

## Ownership and key conventions

The iOS String Catalog and the Android XML files are the masters for their app. The
web app has its own `en.json` and `es.json`. The three are not generated from each
other, but the same thing is called the same everywhere: see the glossary.

- A key says what a text is for, as in `discovery.resultCount`. It stays when the
  wording changes. Android writes it as `discovery_result_count`.
- A key that both apps have means the same and takes the same arguments in both.
- Every text has a comment for the translator: where it appears and what the
  arguments are. Text that is not translated, such as the product name, is marked.
- Never join parts of sentences. Give the count to the plural API of the platform.
- Show known server error codes in the app's own words, and an unknown code as a
  general sentence. Never show the server's diagnostic text.

## Both apps say the same

```sh
rtk proxy python3 -B scripts/check_shared_copy.py
```

This compares the two apps in both languages, key by key. A difference that is
wanted is listed in the script with its reason, for example because each system names
its permissions in its own way. Keys that only one app has are left alone.

## Glossary

Spanish addresses the reader as `tú` and uses one word per concept.

| English | Spanish | Meaning to keep |
|---|---|---|
| Request | Solicitud | Asking for help. Do not swap it with an offer |
| Offer | Oferta | Making help available |
| Post | Publicación | A public request or offer |
| Resource, listing | Recurso | A service or place in the directory, taken from a source. Being listed means neither taking part nor being open now |
| Public place | Lugar público | A place whose address may be shown |
| Accepted connection | Conexión aceptada | Two people agreed. It is no guarantee of safety |
| Arrangement | Acuerdo | What the two people agreed to do |
| Approximate area | Área aproximada | The published ZIP code or county |
| Exact location | Ubicación exacta | A person's precise position, only over the private connection |
| Private connection | Conexión privada | The short, encrypted exchange for an exact location. The server can read ordinary chat |
| Evidence | Evidencia | What supports a fact or a verification |
| Report | Reporte, reportar | Telling moderators about a problem |
| Block | Bloqueo, bloquear | Ending contact with a person |
| Steward | Gestor, gestión | Who looks after a resource |
| Claim (a resource) | Reclamar | Asking to look after a resource |
| Expire | Vencer | A time limit passed |
| Decline, deny | Rechazar | |
| Handle | Identificador | The account's public name |
| Owner | Propietario | |

The web app still uses `denuncia` for a report in some places, and `Configuración`
where the apps say `Ajustes`.

## Languages of the app, the account and the server

The choice under Settings changes the app only. Notifications and emails follow the
language saved in the account, under Account, Preferences. The app says so beside the
choice. The server knows English and Spanish, so a third language also needs its
notification and email copy there.

Dates, times and numbers use the app's language in the regional style of the phone.
Distances are in miles, and arrangements keep their own time zone.

## The example files

`seed.json` holds five messages with context and arguments. `scripts/mobile_localization.py`
turns them into the example resources in `examples/` and checks them against the web
copy. They show the format. They are not the app's copy.

```sh
rtk proxy python3 -B scripts/mobile_localization.py --check
rtk proxy python3 -B -m unittest discover -s scripts -p 'test_mobile_localization.py'
```

## For the Spanish reviewer

No Spanish speaker has reviewed the copy yet, and nobody has tried the apps with
VoiceOver or TalkBack. Set the language to Español under Settings and read these
first, because a mistake in them can cost somebody their safety, privacy or account:

| Texts | Where in the app | Keys start with |
|---|---|---|
| Consent | Account, after signing in for the first time or when the policies change | `consent`, `safety.consent` |
| Help lines and "not for emergencies" | Home, at the top and near the end | `home` |
| Reporting and blocking | A post or resource, or a connection in the Inbox: Report, Block. What a block does: Account, Safety | `safety` |
| Exact location | Account, Inbox, an accepted connection, then Private exact-location exchange. Read it before starting, while connected and after it ends | `location` |
| What a post makes public | Account, new request or offer: the part before the publish button | `posting`, `attachments` |
| Deleting posts, messages and the account | Account, your posts; a message in a chat; Account, Account privacy | `posts`, `chat.remove`, `privacy` |
| Verification | Account, Verification | `verification` |
| Moderation | Account, Moderation and Verification review. Only accounts with that role see them, so read them in the catalog | `moderation`, `evidence` |

Check that each text is true to the English, sounds natural to Spanish speakers in the
United States, and uses the glossary's words. Then use a screen reader on the same
screens. Names in the table follow iOS; Android writes `safety_consent_…`.
