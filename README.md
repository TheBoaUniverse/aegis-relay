# Aegis Relay

Online relay for Aegis Protocol and Aegis Protocol: WarZ. Lets players on school Wi-Fi play together:
the host clicks **Host Online** and gets a code, friends click **Join Online** and type it.
The game world runs on the host's laptop; this server only passes packets between players.

Runs on Render's free plan (Docker). No dependencies: one Java file.

- `GET /health` shows how many rooms and players are online.
- `wss://<this server>/host` and `/join?code=XXXXXX` are used by the games.
