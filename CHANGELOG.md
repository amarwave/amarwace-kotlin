# Changelog

## 1.7.0

- Audio and video calls, for two people or a group: see the library `amarwave-kotlin-calls`. It uses the new `apiUrl`.

## 1.6.0

- The client never gives up. Before, it stopped after 5 failed tries and stayed offline. `maxRetries` still sets a limit; its default is now 0, no limit.
- New: `checkConnection()`. Call it when the app is opened again and when the network changed, to come back at once. See the README.
- A dead connection is noticed after about 40 seconds. Before, it took up to 150 seconds. The defaults are now `activityTimeout: 25000` and `pongTimeout: 15000`.
- New: `connectTimeout`, 20 seconds. Connecting, or asking your auth endpoint, no longer waits forever on a bad network.
- The login of a private channel and the user sign-in are tried again when your server cannot be reached or answers 5xx, 408 or 429. A refusal, such as 403, is final.
- The wait between tries is partly random, so that not everybody comes back at the same moment.
- Fix: an auth endpoint that did not answer could stop the pings and the reconnect.

## 1.5.0

- New: `subscriptionCount` and the event `subscription_count` on a channel, the live number of subscribers. Turn it on in the settings of your app.
- New: `aw.user.watchlist` tells which users are online, with the events `online` and `offline`. Your server says whom a user may watch.

## 1.4.0

- New: `beams.opened()` tells AmarWave that somebody opened a notification. You see the numbers in the dashboard.
- New: `beams.delivered()` tells that a notification arrived while the app is open.

## 1.3.0

- New: `aw.signin()` says which user is on the connection, and `aw.user` gets the events your server sends to this user.
- New: when your server disconnects the user, the client stays away until `connect()`.
- New: cache channels tell `cache_miss` when there is no last event.
- Fix: the client now reconnects when the server closes the connection in the normal way.

## 1.2.0

- New: Beams, push notifications for your app through your own Firebase project. See `aw.beams()`.

## 1.1.1

- Fix: TLS (`wss://` and `https://`) is now on by default. Before, a client without `forceTLS = true` tried plain `ws://` and could not connect to amarwave.com.
- TLS is off by default only for a local server: `localhost`, `*.localhost`, `127.x.x.x`, `::1`, `10.x.x.x`, `172.16.x.x` to `172.31.x.x` and `192.168.x.x`.
- Do you connect to a public host without TLS? Set `forceTLS = false`. Your own `true` or `false` always wins.
- `AmarWaveConfig.forceTLS` is now `Boolean?`, where `null` means the default. Code that only sets it needs no change.
