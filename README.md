# KalliCloud

Ein modulares Minecraft-Cloudsystem mit:
- Master + Wrapper Architektur
- Auto-Scaling, Queueing, Load-Balancing
- REST API + Live WebSocket
- Web Dashboard
- Persistenz (SQLite / MySQL / MongoDB)
- Monitoring + Alerts + zentrales Logging

## Features

### Core
- Server starten/stoppen/restarten (graceful + force)
- Crash-Detection (Server + Wrapper)
- Auto-Recovery und Player-Transfer bei Ausfall
- Restart-Guards mit Port-Check, Retry/Backoff und Locking gegen Doppel-Neustarts
- Config-Reload mit Backup
- Template-Diff, Snapshot, Rollback

### Scaling / Queue / Routing
- Auto-Scaling Policies pro Group
- Manual Scaling Commands
- Queue mit Priorität, Timeout und AFK-Handling
- Load Balancing (Least Loaded, Round Robin, ...)
- Wrapper Draining (kein neues Routing auf draining Wrapper)

### Permissions / Social
- Cross-Server Permission-Sync
- Runtime Permission-Enforcement im Master Join-/Switch-Pfad
- Cloud-Permissions als Standard-System ohne LuckPerms-Pflicht
- Separates Proxy-/Spigot-Permission-Enforcer-Plugin im externen Plugin-Workspace `D:\Programmieren\IntelliJ\kallifabioCloud-Plugins\CloudPermissionEnforcer`
- REST Permission-Profile und Permission-Check Endpoints für eigene Minecraft-Plugins
- Friend-/Party-Daten persistent im DataStore
- Pending Friend/Party Requests persistent inkl. TTL + Cleanup Job

### API / Dashboard / Security
- REST API (`/api/v1/*`)
- Vollständige OpenAPI-Spezifikation unter `/openapi.yml`
- Live WebSocket Stream
- Dashboard mit TailwindCSS
- Dashboard Unterseiten (`/dashboard/overview`, `/dashboard/servers`, `/dashboard/monitoring`, `/dashboard/operations`, `/dashboard/setup`, `/dashboard/advanced`, `/dashboard/console`)
- Server-Detailseiten (`/dashboard/server/<name>`) mit Live-Metriken, Logs, Quick-Actions und File-Browser
- Wrapper-Detailseiten (`/dashboard/wrapper/<id>`) mit Kapazität, Serverliste und Wrapper-Operations
- Sicherer File-Browser für verwaltete Server-/Template-Dateien
- Live Console im Dashboard (Screen-Auswahl, Tail, Command-Send)
- API Key Auth mit Rollen (`VIEWER`, `OPERATOR`, `ADMIN`, `OWNER`)
- Kurzlebige Dashboard-Sessions statt dauerhaftem API-Key im Browser
- Key Rotation Endpoint
- Optional TLS für REST + WSS
- Rate Limiting
- Zentrale MOTD-/Slots-Konfiguration fuer Proxy, Dashboard und Plugins

---

## Architektur

- `Master`
  - Orchestrierung, Routing, Scaling, Monitoring, API
- `Wrapper`
  - Hostet und überwacht `Serverprocess` Instanzen
- `CloudDataStore`
  - Persistenz-Layer für Spieler, Queue, Party, Permissions, Pending Requests
- `CloudHttpServer` + `LiveWebSocketServer`
  - API, Dashboard, Live-Updates

---

## Voraussetzungen

- Java 20+ (empfohlen 21)
- Optional: MySQL oder MongoDB

> Hinweis: `mvnw`/`mvnw.cmd` laden Maven automatisch aus `distributionUrl` in `.mvn/wrapper/maven-wrapper.properties`.

---

## Build & Start

```bash
./mvnw -DskipTests compile
./mvnw test
./mvnw package
```

Start:

```bash
java -jar target/*.jar --combined
```

Modi:
- `--master`
- `--wrapper`
- `--combined`

---

## Quick Start Single-Host

Ziel: Master, Wrapper, Proxy und Lobby laufen auf **einem** Server.

1. Build + Start:
```bash
./mvnw -DskipTests package
java -jar target/*.jar --combined
```
2. In `config/CloudSystem_Config.yml`:
```yml
CloudMaster:
  Network:
    GameHost: auto
    EnforceBackendBind: true
    BackendBindAddress: auto
CloudWrapper:
  RouteHost: auto
```
3. In der Cloud-Konsole:
```text
reloadconfig
networkdoctor --fix
restartserver Proxy-1
restartserver Lobby-1
```
4. Minecraft-Join:
```text
<deine-server-ip>:25577
```

---

## Quick Start Multi-Host

Ziel: Server 1 = Master/Proxy, Server 2 = zusätzliche Game-Backends.

1. Server 1 starten:
```bash
java -jar target/*.jar --master
java -jar target/*.jar --wrapper
```
2. Server 2 starten:
```bash
java -jar target/*.jar --wrapper
```
3. `CloudMaster.Network.ConnectHost` auf beiden Wrappern auf die Master-IP setzen. Zusaetzlich `CloudMaster.Network.WrapperToken` aus der Master-Config in die Config jedes Wrappers kopieren, sonst lehnt der Master die Registrierung ab. Templates holt sich ein Wrapper auf einem anderen Rechner automatisch vom Master (siehe "Betrieb & Ausfallsicherheit").
4. Pro Wrapper den erreichbaren Route-Host automatisch erkennen lassen oder fest setzen:
```yml
CloudWrapper:
  RouteHost: auto
```
Optional fest pro Root-Server:
- Server 1: `CloudWrapper.RouteHost: <private-ip-server1>`
- Server 2: `CloudWrapper.RouteHost: <private-ip-server2>`
- Alternativ als Umgebungsvariable: `KALLICLOUD_ROUTE_HOST=<private-ip-des-root-servers>`
5. Backend-Bind für Single-Host und Multi-Host automatisch:
```yml
CloudMaster:
  Network:
    EnforceBackendBind: true
    BackendBindAddress: auto
```
Bei `auto` gilt: Single-Host bindet auf `127.0.0.1`, Multi-Host-Backends binden auf `0.0.0.0`, damit der Proxy sie ueber die Wrapper-Route erreichen kann.
6. Firewall:
- Proxy-Port (z. B. `25577`) öffentlich
- Backend-Ports nur intern/zwischen den Host-IP-Adressen erlauben
7. Danach:
```text
reloadconfig
networkdoctor --fix
```

---

## Absicherung & Bridge

### Was beim Update zu beachten ist
- **Master-Kanal:** Nur registrierte Wrapper (mit Wrapper-Token) duerfen Nachrichten senden. Master, Wrapper und Proxy-Plugin muessen denselben Stand haben.
- **Plugin-Keys:** BungeeSystem und Lobbysystem bekommen eigene Keys (`CloudMaster.API.ProxyPluginKey` / `LobbyPluginKey`) mit genau den benoetigten Rechten. Steht in einer Plugin-Config noch der Admin-Key, wird er beim naechsten Start ersetzt. **Danach den Admin-Key einmal rotieren** - er lag vorher auf den Gameservern.
- **API:** `config/get` liefert Keys, Tokens und Passwoerter nur maskiert; sicherheitsrelevante Werte setzt nur der OWNER; der Datei-Browser braucht ADMIN.
- **Statische Server** behalten ihre Dateien: aus dem Template kommen nur JARs und neue Dateien.
- **Abgestuerzte Server** starten mit gleichem Namen und Port neu. Bricht die Verbindung zu einem Wrapper ab, wartet der Master `CloudMaster.Recovery.WrapperReconnectGraceSeconds` (45), bevor er ersetzt.

### Bridge (BungeeSystem)
Neue Cloud-Server werden ohne Proxy-Neustart am Proxy angemeldet. Party-Switch (nur durch den Leader), Queue und Server-Ausfall verschieben Spieler wirklich: der Master legt einen Auftrag an (`POST /api/v1/players/transfer`), der Proxy holt ihn ab (`/api/v1/proxy/transfers/claim`). Neu verbindende Spieler landen auf der leersten Lobby (`bridge.balance-lobbies`).

### Velocity
Liegt ein Velocity-Jar im Proxy-Template (erkannt am Inhalt, Dateiname egal), schreibt die Cloud `velocity.toml` (Port, Online-Mode, `legacy`-Forwarding) statt der BungeeCord-`config.yml`. In `plugins/` des Templates gehoert `KalliCloud-VelocitySystem.jar` (Bridge, Lobby-Wahl, Kick-Fallback, Syncproxy, Freunde, Party, Clans, `/msg` und Strafen-Befehle wie im BungeeSystem).

### Mutes und Platzhalter
Der Spigot-Permission-Enforcer setzt Cloud-Mutes auf dem Backend durch (`cloud.enforceMutes`) - noetig, weil Proxys signierten Chat nicht abbrechen koennen. Mit PlaceholderAPI gibt es `%kallirank_group%`, `_prefix`, `_suffix`, `_weight` (Rang) zusaetzlich zu den `%kallicloud_*%`-Platzhaltern des Lobbysystems.

### Dashboard "Betrieb"
`/dashboard/control`: pausierte Gruppen freigeben, wartende Starts, Netzwerk-Wartung, Backups, Module, API-Keys (OWNER) und Audit-Log.

### Raenge
Der Spigot-Permission-Enforcer zeigt Prefix/Suffix der Gruppe in Chat, Tablist und ueber dem Kopf; die Tablist ist nach `weight` sortiert (`cloud.nametags`).

---

## Betrieb & Ausfallsicherheit

### Crash-Loop-Schutz
Stuerzen Server einer Gruppe immer wieder ab (Ersatzserver bekommen neue Namen, die Einzel-Quarantaene greift dann nicht), wird die **Gruppe** pausiert: kein Autoscaling, keine Ersatzserver, Starts werden blockiert. Spieler werden weiterhin in die Lobby verschoben.
```yml
CloudMaster.Recovery.CrashLoop:
  Enabled: true
  Threshold: 4          # Abstuerze ...
  WindowSeconds: 300    # ... in diesem Zeitfenster
  AutoResumeMinutes: 0  # 0 = nur manuell freigeben
```
Konsole: `crashloop` (zeigt pausierte Gruppen), `crashloop resume <gruppe>` · API: `POST /api/v1/recovery/crashloop/resume` · Zustand unter `GET /api/v1/recovery/state`.
Beim Pausieren entsteht ein CRITICAL-Alert (Dashboard und Webhook, `CloudMaster.Alerts.WebhookUrl`), danach alle 10 Minuten eine Erinnerung, solange die Gruppe pausiert bleibt.

### Backups (Cloud-Daten, Templates, Welten)
```text
backup create full                      # config, templates, data
backup create templates [gruppe]        # alle oder ein Template
backup create worlds <gruppe> <server>  # alle Welten (level.dat) eines Servers
backup list
backup restore <datei>                  # Templates/Welten zurueckspielen
backup delete <datei>
```
`restore` legt vorher eine Sicherheitskopie unter `restore_safety/<zeit>/` an und verweigert Welten laufender Server (erst stoppen). Config/Daten eines Voll-Backups werden nie automatisch ueberschrieben, dafuer `POST /api/v1/backups/restore-staging` nutzen. Aufbewahrung und Zeitplan:
```yml
CloudMaster.Backup:
  AutoIntervalHours: 0   # >0 = Templates automatisch sichern
  KeepLast: 20
```
Templates und Cloud-Daten werden auf dem Dateisystem des Masters gesichert. **Welten von Servern auf anderen Rechnern** packt der Wrapper selbst und laedt das Archiv ueber die Wrapper-API zum Master hoch (Auth: Wrapper-Token); der Restore laeuft umgekehrt, mit Sicherheitskopie auf dem Wrapper. Das passiert asynchron: `backup create worlds <gruppe> <server> [wrapper]` bzw. `backup restore <datei> [wrapper]` melden eine Task-ID, Status mit `backup tasks` oder `GET /api/v1/backups/tasks?id=`. Die Wrapper-ID wird aus dem laufenden Server erkannt oder per Parameter `wrapper` mitgegeben.

### API-Keys, Rollen (RBAC) und Audit-Log
Neben den vier Keys aus der Config gibt es benannte Keys (nur als SHA-256-Hash gespeichert, der Klartext wird einmal angezeigt) und eigene Rollen mit expliziten Permissions, z.B. fuer ein Lobby-Plugin, das keinen ADMIN-Key braucht.
```text
apikey role lobby-plugin read,players.write,selectors.*
apikey create lobby-1 lobby-plugin 90     # 90 Tage gueltig
apikey revoke lobby-1
apikey rotate lobby-1                     # neuer Key, der alte ist sofort ungueltig
```
Dasselbe per REST (OWNER-Key noetig, `CloudMaster.API.OwnerKey` setzen): `GET/POST /api/v1/auth/keys`, `POST /api/v1/auth/keys/revoke`, `GET/POST /api/v1/auth/roles`, `POST /api/v1/auth/roles/delete`. Bekannte Permissions: `read, servers.control, wrappers.drain, alerts.clear, webhook.test, console.send, backups.create, backups.restore, recovery.manage, groups.manage, templates.manage, config.write, files.write, players.write, selectors.write, permissions.manage, modules.manage, audit.read, keys.manage, admin` (Wildcards `*` und `servers.*`).

Jeder schreibende Request und jeder Auth-Fehler landet mit Key-Name, Rolle, IP, Pfad und Status im Audit-Log (`logs/audit/audit-<datum>.jsonl`, abrufbar ueber `GET /api/v1/audit/log?actor=&method=&minStatus=&path=&limit=`). Es werden nie Keys oder Request-Bodies protokolliert. Auch lesende Zugriffe auf Keys, Rollen, Audit-Log, Config, Dateien, Backups und Template-Downloads werden protokolliert. Aufbewahrung: `CloudMaster.API.Audit.RetentionDays` (Standard 30, `0` = nie loeschen). Benannte Keys mit Ablaufdatum warnen 7 Tage vorher (Log, Event `API_KEY_EXPIRING`, Alert) und lassen sich per `apikey rotate` bzw. `POST /api/v1/auth/keys/rotate` erneuern.

### Prometheus
`GET /metrics` (alias `/api/v1/metrics/prometheus`), Auth mit `Authorization: Bearer <key>` (ein VIEWER-Key reicht):
```yml
scrape_configs:
  - job_name: kallicloud
    metrics_path: /metrics
    authorization: { credentials: "<viewer-key>" }
    static_configs: [{ targets: ["master:8081"] }]
```
Metriken: Server (Spieler, TPS, CPU, RAM, Disk/Netz), Gruppen (Server, Spieler, Abstuerze, Crash-Loop-Pause), Wrapper (CPU, RAM, Server, Health), zurueckgestellte Starts, API-Requests nach Methode/Statusklasse.

### Ueberlastschutz
Ein Wrapper bekommt nur dann einen neuen Server, wenn CPU unter dem Limit liegt, nach dem Start noch RAM-Reserve frei bleibt und nicht schon zu viele Server gleichzeitig hochfahren. Passt gerade kein Wrapper, wird der Start **zurueckgestellt** und alle 3 s erneut versucht (statt verworfen).
```yml
CloudMaster.Overload:
  Enabled: true
  MaxCpuPercent: 85
  ReserveRamMb: 512            # auf kleinen Wrappern hoechstens 1/8 des RAM
  MaxConcurrentStartsPerWrapper: 2
  DeferTimeoutSeconds: 300
```
Zusaetzlich misst der **Wrapper** vor jedem Start den tatsaechlich freien RAM (`MemAvailable` unter Linux). Sind weniger als `MinFreeRamMb` plus die Haelfte des Server-RAM frei, lehnt er den Start ab (`START_REJECTED`); der Master stellt ihn zurueck, sperrt diesen Wrapper fuer 60 s und zaehlt es nicht als Absturz.
```yml
CloudWrapper:
  HostMemoryCheck: true
  MinFreeRamMb: 256
```

### Multi-Node
- **Wrapper-Token:** Wrapper melden sich mit `CloudMaster.Network.WrapperToken` an (wird beim ersten Start erzeugt). Ohne passenden Token lehnt der Master die Registrierung ab und meldet `WRAPPER_AUTH_FAILED`. Abschaltbar mit `RequireWrapperToken: false` (nicht empfohlen).
- **Template-Sync:** Ein Wrapper-Prozess auf einem anderen Rechner laedt Templates vor dem Start vom Master (`/api/v1/wrapper/templates/*`, Auth ueber den Wrapper-Token) und nur, wenn sich das Template geaendert hat. Bei TLS mit selbstsigniertem Zertifikat `CloudWrapper.TemplateSync.BaseUrl` setzen; `CloudWrapper.TemplateSync.Enabled: false` schaltet es ab. Im Combined-Modus entfaellt der Sync.
- **Scheduling:** `CloudMaster.Scheduling.Strategy`: `LEAST_LOAD` (Standard), `SPREAD` (Server einer Gruppe auf moeglichst viele Nodes) oder `PACK` (vollsten passenden Node zuerst). Pro Gruppe kann `ServerGroup.<Name>.Nodes: [wrapper-1, wrapper-2]` die erlaubten Wrapper einschraenken (leer = alle).
- Weltdaten bleiben auf dem Node des Servers. Welt-Backups und -Restores laufen ueber den jeweiligen Wrapper (siehe Backups).

### Persistente Server
Gruppen mit `Dynamic: false` (ausser Proxys) oder `ServerGroup.<Name>.Persistent: true` behalten Name, Wrapper und Port. Ist der Wrapper weg oder voll, **wartet** der Server, statt woanders mit leerer Welt neu zu beginnen. `persistent` zeigt die Zuordnungen, `persistent release <server>` loest eine (die Dateien bleiben auf dem alten Wrapper). Jeder Wrapper hat dafuer eine feste ID (`data/wrapper-id` oder `CloudWrapper.Id`) - diese Datei beim Kopieren eines Wrappers nicht mitnehmen.

### Server-Software automatisch laden
```yaml
ServerGroup:
  Lobby:
    Software: paper
    Version: latest      # oder "1.21" (neueste 1.21.x) oder genau "1.21.4"
  Proxy:
    Software: proxy
    Download: velocity   # paper, folia, velocity, waterfall, purpur, vanilla, fabric, bungeecord
    Version: "3"
```
Enthaelt das Template beim ersten Start kein Jar, wird es von der offiziellen Quelle geladen (Pruefsumme, wo die Quelle eine liefert - BungeeCord und Fabric tun das nicht). "latest" waehlt die neueste stabile Version, die mit dem Java des Masters laeuft. Ein vorhandenes Jar ersetzt nur `software update <gruppe>` (das alte liegt dann in `templates_versions/software/`). Ohne `Version` passiert nichts; abschalten mit `CloudMaster.Software.AutoDownload: false`.

### Docker
`ServerGroup.<Name>.Runtime: docker` startet Backend-Server in Containern (`DockerImage`, Vorgabe `eclipse-temurin:21-jre`). Der Port wird nur auf der Bind-Adresse veroeffentlicht, die Plugins erreichen den Master ueber `host.docker.internal`. Proxys bleiben normale Prozesse. Unter Windows/Docker Desktop ist der Dateizugriff ueber die Ordnerfreigabe langsam (die erste Welterzeugung dauert Minuten); das Start-Limit ist fuer Container deshalb 10 Minuten (`StartTimeoutSeconds` je Gruppe). Produktiv ist Docker vor allem unter Linux sinnvoll.

### Mehrere Proxys
`/msg`, `/reply`, Party-, Clan- und Team-Chat, Einladungen, `/find` und `/glist` funktionieren ueber alle Proxys (BungeeCord und Velocity gemischt). Ignorier-Listen, `/togglemsg` und offene Freundschaftsanfragen liegen noch auf dem jeweiligen Proxy.

### Multi-Master (Ausfallsicherheit fuer den Master)
Aktiv/Standby: Alle Master teilen sich eine **MySQL**-Datenbank, genau einer fuehrt. Faellt er aus, uebernimmt ein Standby nach Ablauf der Sperre (ca. 10-15 s). Laufende Server werden dabei weder gestoppt noch doppelt gestartet.

1. Auf allen Mastern: dieselbe `CloudMaster.Database` (mysql) und derselbe `CloudMaster.Network.WrapperToken`.
2. `config/Cluster.yml`:
   ```yaml
   Cluster:
     Enabled: true
     Mode: ACTIVE_PASSIVE
     NodeId: master-a          # pro Master verschieden (leer = wird erzeugt)
     ApiUrl: http://10.0.0.1:8081   # so erreichen die anderen diesen Master
     LeaseTtlSeconds: 15
     SyncSeconds: 20
     TakeoverSettleSeconds: 30
   ```
3. Wrapper: in deren `CloudSystem_Config.yml` die weiteren Master eintragen, Format `host[:tcpPort[:udpPort[:apiPort]]]`:
   ```yaml
   CloudMaster:
     Network:
       FailoverHosts: ["10.0.0.2"]
   ```
   Die Plugin-Configs bekommen die API-Adressen aller Master automatisch (`cloud.api-fallback-urls` bzw. `cloud.fallbackUrls`).

Ein Standby spiegelt Config, Gruppen, Selektoren, API-Keys und Templates des fuehrenden Masters (rechnerbezogene Werte wie Hostname und Ports bleiben) und beantwortet nur Health, Metriken und Cluster-Status; alles andere mit `503`. **Aenderungen daher immer am fuehrenden Master machen.** Nicht gespiegelt werden Backups, Module und `Cluster.yml`. Der Abgleich enthaelt Schluessel: ueber unsichere Netze nur mit TLS betreiben. Ein bestehendes `Cluster.yml` mit `Mode: MULTI_MASTER` (alte Vorlage) aktiviert nichts.

### Module
Erweiterungen ohne Core-Aenderung: JAR nach `modules/`, darin eine `module.json` (`name`, `version`, `main`, optional `depends`) und eine Klasse, die `de.kallifabio.cloud.module.CloudModule` erweitert. Ueber `context()` registriert ein Modul Befehle, REST-Routen (`/api/v1/modules/<name>/<pfad>`), Event-Listener und Timer; alles wird beim Deaktivieren automatisch entfernt. Verwaltung: `modules list|reload|trust <n>|enable <n>|disable <n>`, `GET /api/v1/modules`.

**Sicherheit:** Ein Modul laeuft mit den Rechten der Cloud, eine echte Sandbox gibt es in der JVM nicht. Deshalb wird ein JAR erst geladen, nachdem du es mit `modules trust <name>` freigegeben hast (SHA-256 in `modules/trusted-hashes.txt`; wird die Datei veraendert, ist die Freigabe weg; `CloudMaster.Modules.RequireTrust: false` schaltet das ab). Zusaetzlich darf ein Modul nur die Cloud-APIs benutzen, die es in `module.json` unter `capabilities` (`commands`, `routes`, `events`, `scheduler`) deklariert hat. Eine lauffaehige Vorlage liegt in `examples/hello-module/`.

### Syncproxy, Netzwerk-Wartung, Cloudflare-DNS
- Das BungeeSystem-Plugin uebernimmt MOTD, Slot-Anzeige (netzwerkweite Spielerzahl, optional Fake-Slots) und Wartungsmodus aus der Cloud (`syncproxy.enabled`). Alle Proxys antworten dadurch identisch.
- Netzwerkweite Wartung: `networkmaintenance on|off|add <name|uuid>|remove <name|uuid>` (alias `maintenance`) oder `POST /api/v1/network/maintenance`. Auf die Proxys kommen nur Whitelist-Eintraege oder Spieler mit `cloud.maintenance.bypass`.
- **Lobby-Fallback-Kette:** Wird ein Spieler von seinem Server gekickt (Absturz, Neustart), leitet das Plugin ihn durch `fallback.chain` (Servernamen oder `group:Lobby`) weiter, mit Schleifenschutz (`max-hops`) und Ausnahmen fuer Bans (`ignore-reasons`).
- **Cloudflare-DNS** (eingebautes Modul): haelt einen A-Record auf die oeffentlichen IPs aller Proxys, die online sind. Es werden nur Records angefasst, die die Cloud selbst angelegt hat.
```yml
CloudMaster.Cloudflare:
  Enabled: false
  ApiToken: ""      # Token mit Zone.DNS:Edit fuer genau diese Zone
  ZoneId: ""
  RecordName: "mc.example.com"
  PublicIp: ""      # optional, wenn Wrapper nur private Adressen melden
  PublicIpv6: ""    # optional, feste IPv6 (AAAA-Record)
  Srv:
    Enabled: false  # _minecraft._tcp.<RecordName> mit dem Port jedes Proxys
  Ttl: 60
  SyncSeconds: 30
```
Konsole: `cloudflare status|sync`. Verwaltet A-, AAAA- und (optional) SRV-Records; die API-Aufrufe sind gegen einen Stub-Server getestet, noch nicht gegen ein echtes Cloudflare-Konto.

### Template-Speicher (S3 oder SFTP)
Das eingebaute Modul `TemplateStorage` gleicht `templates/` mit einem S3-kompatiblen Speicher (AWS S3, Cloudflare R2, Garage, ...) oder einem SFTP-Server ab. Ohne `Type` ist es aus (`CloudMaster.Modules.Enabled` muss an sein).
```yml
CloudMaster.TemplateStorage:
  Type: none              # none | s3 | sftp
  AutoPullMinutes: 0      # 0 = aus
  S3:
    Endpoint: ""          # leer = AWS; sonst z.B. https://s3.example.com
    Region: us-east-1
    Bucket: ""
    Prefix: templates
    AccessKey: ""
    SecretKey: ""
    PathStyle: true       # false = https://<bucket>.<host>
  Sftp:
    Host: ""
    Port: 22
    Username: ""
    Password: ""          # mit PrivateKey: nur die Passphrase des Schluessels
    PrivateKey: ""        # Pfad zur Schluesseldatei
    Path: templates
    HostKeyFingerprint: ""  # SHA256:..., Ausgabe von: ssh-keyscan <host> | ssh-keygen -lf -
```
- Konsole: `templatestorage status|list|push <template|all>|pull <template|all>`. API: `GET /api/v1/modules/templatestorage/status|list`, `POST .../push|pull` mit `{"template":"Lobby"}` oder `"all"` (`modules.manage`).
- Push laedt je Template ein ZIP und ein Manifest mit SHA-256 hoch; Pull prueft die Pruefsumme und tauscht das Template erst danach komplett aus. Der alte Stand liegt in `templates_versions/<template>/` (zurueck mit `templaterollback`, Versionen werden nicht automatisch geloescht).
- Pull laedt nur, wenn sich der Speicher seit dem letzten Abgleich geaendert hat; lokale Aenderungen bleiben bis dahin erhalten. **Beim ersten Abgleich gewinnt beim Pull der Speicher.** Push ueberschreibt den Speicherstand ohne Rueckfrage.
- Ohne passenden `HostKeyFingerprint` wird keine SFTP-Verbindung aufgebaut (bewusst abschalten: `Sftp.InsecureAcceptAnyHostKey: true`). Passt der Fingerabdruck nicht, nennt die Fehlermeldung den angebotenen Schluessel.
- **Wer den Speicher beschreiben kann, bestimmt, welche Plugins auf deinen Servern laufen.** Zugangsdaten eng begrenzen und ausserhalb des eigenen Netzes nur `https` verwenden. Den Abschnitt darf ueber die API nur der OWNER-Key aendern.
- `AutoPullMinutes` laeuft nur auf dem fuehrenden Master. `templates_test/` wird nicht abgeglichen. S3-Uploads sind auf 5 GB je Template begrenzt (kein Multipart).

---

## Konfiguration

Wichtige Dateien:
- `config/CloudSystem_Config.yml`
- `config/ServerGroups.yml`
- `config/Cluster.yml`

### API Keys
- `CloudMaster.API.AdminKey`
- `CloudMaster.API.DashboardKey`

### TLS
- `CloudMaster.API.TLS.Enabled`
- `CloudMaster.API.TLS.KeystorePath`
- `CloudMaster.API.TLS.KeystorePassword`
- `CloudMaster.API.TLS.KeystoreType`
- `CloudMaster.Network.ProxyOnlineMode` (Default: `true`)
- `CloudMaster.Network.TcpPort` (Master TCP, Default: `54555`)
- `CloudMaster.Network.UdpPort` (Master UDP, Default: `54777`)
- `CloudMaster.Network.ConnectHost` (Wrapper Zielhost)
- `CloudMaster.Network.GameHost` (`auto` empfohlen; globaler Fallback für Proxy->Backend-Routen)
- `CloudWrapper.RouteHost` (`auto` empfohlen; pro Root-Server erreichbare Backend-Adresse)
- `CloudMaster.Network.ProxyBindHost` (Proxy listener bind, Default: `0.0.0.0`)
- `CloudMaster.Network.EnforceBackendBind` (erzwingt Backend `server-ip`)
- `CloudMaster.Network.BackendBindAddress` (`auto` empfohlen; Single-Host `127.0.0.1`, Multi-Host `0.0.0.0`)
- `CloudMaster.Network.ForwardingSecret` (Proxy forwarding secret sync)

### Runtime Permission Enforcer
- `CloudMaster.Permissions.Runtime.Enabled`
- `CloudMaster.Permissions.Runtime.Provider` (`cloud` Standard)
- `CloudMaster.Permissions.Runtime.EnforcePrefixSuffix`
- `CloudMaster.Permissions.Runtime.PermissionPrefixFilter` (Default: `cloud.`)
- `CloudMaster.Permissions.Runtime.CloudSyncCommand` (optional, Platzhalter: `{uuid}`, `{server}`)

Separates Plugin:

- Spigot/Paper: `D:\Programmieren\IntelliJ\kallifabioCloud-Plugins\CloudPermissionEnforcer\spigot`
- Bungee/Waterfall: `D:\Programmieren\IntelliJ\kallifabioCloud-Plugins\CloudPermissionEnforcer\proxy-bungee`
- Build-Hinweise: `D:\Programmieren\IntelliJ\kallifabioCloud-Plugins\CloudPermissionEnforcer\README.md`

### Monitoring Thresholds (konfigurierbar)
- `CloudMaster.Monitoring.CPU.Warning`
- `CloudMaster.Monitoring.CPU.Critical`
- `CloudMaster.Monitoring.Memory.Warning`
- `CloudMaster.Monitoring.Memory.Critical`
- `CloudMaster.Monitoring.TPS.Warning`
- `CloudMaster.Monitoring.TPS.Critical`
- `CloudMaster.Monitoring.RequiredConsecutiveBreaches`
- `CloudMaster.Monitoring.Cooldown.WarningMs`
- `CloudMaster.Monitoring.Cooldown.CriticalMs`
- `CloudMaster.Monitoring.Cooldown.InfoMs`

### API Port
- `CloudMaster.API.Port` (Default: `8081`)
- Bei Port-Konflikt wird automatisch auf freie Fallback-Ports ausgewichen (Retry aktiv).

Wenn TLS aktiv ist:
- REST läuft über HTTPS
- WebSocket läuft über WSS

---

## Wichtige Commands

### Core / Server
- `help`, `list`, `status`, `reloadconfig`
- `setup [--fix]`
- `systemdoctor [--verbose]`
- `startserver <name> <group>`
- `stopserver <name>`
- `restartserver <name>`
- `forcestopserver <name>`

### Diagnose
- `setup [--fix]`: prüft Templates, JARs und Modloader-Startdateien pro ServerGroup
- `networkdoctor [--fix] [--prune]`: prüft Proxy-/Backend-Routing, Forwarding und stale Routen
- `systemdoctor [--verbose]`: prüft Config-Dateien, Ports, Netzwerk-Bindings, Monitoring-/Recovery-Schwellen, AutoStart und ServerGroups; schreibt `logs/systemdoctor-report-*.json`

### Monitoring / Wrapper
- `alerts`, `clearalerts`, `webhooktest`
- `wrapperinfo`
- `wrapperdrain <wrapperId> [on|off|status]`
- `restartstatus` / `rstatus` (zeigt aktive Restart-Locks + Retry-Zähler)

### Groups / Templates / Scaling
- `groups`, `creategroup`, `deletegroup`
- `groupmaintenance <group> <on|off>`
- `groupwhitelist <group> <uuid1,uuid2,...>`
- `templatediff <group>`
- `templaterollback <group> <version>`
- `templatepull <serverName>`
- `templatepush <serverName> [--clear] [--restart]`
- `capacity [group]` / `cap` (RAM-Headroom, Startbarkeit, Empfehlung pro Group)
- `scalenow <group> <count>`

### Selector-System
- `sign list`
- `sign create <server|group> <target> [layout] [priority] [category] [permission] [region]` (Auto-ID, Auto-Location)
- `sign create <id> <world> <x> <y> <z> <server|group> <target> [layout] [priority]` (explizite Position)
- `sign render [id]`, `sign move <id> <world> <x> <y> <z>`, `sign delete <id>`
- `entityselector list [npc|mob]`
- `entityselector create <npc|mob> <server|group> <target> <entityType> [displayName] [layout] [yaw] [pitch] [priority] [category] [permission] [region]` (Auto-ID, Auto-Location)
- `entityselector create <npc|mob> <id> <world> <x> <y> <z> <server|group> <target> <entityType> [displayName] [layout] [yaw] [pitch] [priority]` (explizite Position)
- `entityselector render [id|npc|mob]`, `entityselector rotate <id> <yaw> <pitch>`, `entityselector delete <id>`
- `selector preview <id>` zeigt Sign-Zeilen, NPC/Mob-Name, Hologramm, Target und Health live an
- `selector templates` listet Presets wie `LobbyNPC`, `GameMob`, `MaintenanceSign`, `QueueSign`
- `selector cleanup [disable|delete]` markiert oder entfernt stale Selector-Ziele
- `selector bulk <enable|disable|layout|permission> groupName=<group> ...` fuer Gruppen-Aktionen
- `selector versions` und `selector rollback <versionFile>` fuer Rollback/Versionierung
- Aliases: `signs`, `cloudsign`, `selectorcenter`, `npcselector`, `mobselector`, `npc`, `mob`

Das CloudSystem ist die zentrale Quelle fuer Signs, NPCs und Mob-Selectoren. Lobby-/Spigot-Plugins sollen die Registry per REST/Java-API abrufen, lokal spawnen/rendern und per Heartbeat melden, ob ein Selector wirklich gespawnt ist.

Wichtige Selector-Felder:
- `selectorType`: `SIGN`, `NPC` oder `MOB`
- `targetType`: ueber `serverName` oder `groupName`
- `category`: z. B. `Lobby`, `BedWars`, `Survival`, `Event`
- `permission`: z. B. `cloud.selector.vip`
- `region`: z. B. `GLOBAL`, `EU`, `US`
- `queueOnFull`, `partyAware`, `fallbackGroup`
- `hologramLines` fuer NPC/Mob-Hologramme mit mehr als 4 Zeilen
- `skinName`, `skinUrl`, `variant`, `baby`, `glowing`

### Server Software Support

KalliCloud kann pro ServerGroup unterschiedliche Minecraft-Server-Software starten:

- `proxy`: BungeeCord, Waterfall, Velocity-kompatible Proxy-JARs
- `paper`: Spigot, Paper, Purpur
- `fabric`: Fabric Server Launcher
- `forge`: Forge Server, inkl. moderner `libraries/.../unix_args.txt` Starts
- `neoforge`: NeoForge Server, inkl. moderner `libraries/.../unix_args.txt` Starts
- `vanilla`: Vanilla Minecraft Server

Beispiel `config/ServerGroups.yml`:

```yml
ServerGroup:
  Survival:
    Software: fabric
    Ram: 4096
    MaxPlayers: 100
    Dynamic: false
    JavaArgs:
      - -Dfile.encoding=UTF-8
    StartArgs:
      - nogui

  Modded:
    Software: neoforge
    Ram: 6144
    MaxPlayers: 80
    Dynamic: false
    StartArgs:
      - nogui
```

JAR-/Template-Erkennung:

- Proxy: `bungeecord.jar`, `waterfall.jar`, `velocity.jar`, `proxy.jar`
- Paper/Spigot/Purpur: `spigot.jar`, `paper.jar`, `purpur.jar`, `server.jar`
- Fabric: `fabric-server-launch.jar`, `fabric-server.jar`, `fabric.jar`, `server.jar`
- Forge: `forge.jar`, `forge-server.jar`, `minecraftforge.jar`, `server.jar`
- NeoForge: `neoforge.jar`, `neoforge-server.jar`, `forge.jar`, `server.jar`
- Vanilla: `server.jar`, `minecraft-server.jar`, `vanilla.jar`

Die Suche ist case-insensitive und akzeptiert auch Versionsnamen wie `fabric-server-launch-1.21.1.jar`, `forge-1.20.1.jar` oder `neoforge-21.1.0.jar`. Moderne Forge/NeoForge-Installationen mit `libraries/.../unix_args.txt` werden ohne Umbenennen gestartet.

### Forge / NeoForge / Fabric Java API

Die Java Cloud API enthaelt zusaetzlich modloader-freundliche Fassaden. Diese Klassen importieren keine Forge-, NeoForge- oder Fabric-Klassen und koennen deshalb in Mods geshadet oder ueber einen kleinen Loader-Adapter genutzt werden.

```java
try (var api = de.kallifabio.cloud.pluginapi.CloudPluginApi.create(
        "http://45.82.120.47:8081",
        "DEIN_PLUGIN_API_KEY"
)) {
    api.fabric().configureGroup("Survival", 4096, 80);
    api.forge().configureGroup("ModdedForge", 6144, 60);
    api.neoForge().configureGroup("ModdedNeoForge", 6144, 60);

    api.fabric().bestServer("Survival").ifPresent(server -> {
        System.out.println("Best Survival server: " + server.serverName());
    });
}
```

Wichtige Einstiege:

- `api.fabric()`
- `api.forge()`
- `api.neoForge()` / `api.neoforge()`
- `api.modLoader(CloudModLoader.FABRIC|FORGE|NEOFORGE)`

Funktionen der Modloader-Fassaden:

- Gruppe auf passende `Software` setzen
- RAM/MaxPlayers/StartArgs konfigurieren
- Server starten, stoppen und restarten
- beste Online-Instanz einer Gruppe finden
- Routing-Entscheidung abfragen
- Queue-Groesse lesen
- Cloud-Permissions eines Spielers pruefen

### Permissions
- `permgroupcreate`, `permgroupgrant`
- `permassign <playerUuid> <group>`
- `permtemp <playerUuid> <permission> <minutes>`
- `permsync <playerUuid>`
- `permprofile <playerUuid>`

### Social
- `friendrequest <fromUuid> <toUuid>`
- `friendaccept <playerUuid>`
- `friendadd`, `friendremove`, `friendlist`, `friendonline`
- `partyinvite <partyId> <playerUuid>`
- `partyaccept <playerUuid>`
- `partycreate`, `partyadd`, `partykick`, `partyswitch`, `partylist`, `partyleader`, `partyremove`

---

## Console Bedienung

- ` /switch <screen>`: wechselt auf einen Screen (z. B. `Proxy-1`)
- ` /screens`: listet verfügbare Screens
- ` /exit`: zurück zum Main-Screen
- ` exit` / `stop`: beendet den Prozess
- `screen <list|main|server>`: Screen-Navigation
- `screentail <server> [lines]`: letzte Zeilen eines Server-Screens
- `screencmd <server> <command...>`: Befehl an laufenden Server senden

Aktueller Status:
- Screen-Input wird im Server-Screen an den lokalen `Serverprocess` gesendet.
- Bei nicht lokal verfügbarem Server erfolgt Warnung + Log-Echo.

---

## REST API (Auszug)

### Auth / Dashboard
- `POST /api/v1/auth/session`
- `POST /api/v1/auth/logout`
- `GET /api/v1/auth/me`
- `POST /api/v1/auth/rotate` (ADMIN)
- `GET /api/v1/dashboard/overview`
- `GET /dashboard`

### Infrastruktur
- `GET /api/v1/health`
- `GET /api/v1/readiness`
- `GET /api/v1/status`
- `GET /api/v1/servers`
- `POST /api/v1/servers/start`
- `POST /api/v1/servers/stop`
- `POST /api/v1/servers/restart`
- `GET /api/v1/wrappers`

### Monitoring
- `GET /api/v1/metrics`
- `GET /api/v1/metrics/history`
- `GET /api/v1/metrics/prometheus`
- `GET /api/v1/alerts`
- `POST /api/v1/alerts/clear`
- `GET /api/v1/system/diagnostics`
- `GET /api/v1/system/doctor`
- `GET /api/v1/system/capacity`
- `GET /api/v1/system/report`
- `GET /api/v1/events/recent`
- `GET /api/v1/signs`
- `GET /api/v1/signs/render`
- `POST /api/v1/signs/upsert`
- `POST /api/v1/signs/delete`
- `GET/POST /api/v1/signs/layouts`
- `GET /api/v1/entity-selectors`
- `GET /api/v1/entity-selectors/render`
- `POST /api/v1/entity-selectors/upsert`
- `POST /api/v1/entity-selectors/delete`
- `GET/POST /api/v1/entity-selectors/layouts`
- `GET /api/v1/selectors`
- `GET /api/v1/selectors/render`
- `POST /api/v1/selectors/upsert`
- `POST /api/v1/selectors/delete`
- `GET/POST /api/v1/selectors/layouts`
- `GET /api/v1/selectors/templates`
- `GET|POST /api/v1/selectors/preview`
- `POST /api/v1/selectors/bulk`
- `POST /api/v1/selectors/cleanup`
- `GET /api/v1/selectors/versions`
- `POST /api/v1/selectors/rollback`
- `POST /api/v1/selectors/heartbeat`
- `GET /api/v1/lifecycle`
- `GET /api/v1/recovery/state`
- `POST /api/v1/recovery/unquarantine`
- `GET /api/v1/incidents`
- `GET /api/v1/backups`
- `POST /api/v1/backups/create`
- `POST /api/v1/backups/restore-staging`
- `POST /api/v1/rolling/restart`
- `GET /api/v1/firewall/check`
- `GET /api/v1/motd`
- `POST /api/v1/motd/update`
- `GET /openapi.yml`

---

### Permissions / Files
- `GET /api/v1/permissions/profile?playerUuid=<uuid>`
- `GET /api/v1/permissions/check?playerUuid=<uuid>&permission=<node>`
- `POST /api/v1/permissions/group`
- `POST /api/v1/permissions/assign`
- `POST /api/v1/permissions/temp`
- `GET /api/v1/files/list?scope=server|template|wrapper&...`
- `GET /api/v1/files/read?scope=server|template|wrapper&...`
- `POST /api/v1/files/write`
- `POST /api/v1/files/mkdir`
- `POST /api/v1/files/delete`

Der File-Browser ist auf verwaltete Cloud-Pfade begrenzt und blockiert Path-Traversal.

---

### Operations / Setup
- `GET /api/v1/setup/report`
- `POST /api/v1/wrappers/drain`
- `GET /api/v1/logs/recent`
- `GET /api/v1/logs/search?query=<text>&level=<level>&limit=<n>`
- `GET /api/v1/audit/recent?limit=<n>`
- `GET /api/v1/console/screens`
- `GET /api/v1/console/tail?serverName=<name>&limit=<n>`
- `POST /api/v1/console/send`

---

## API Dokumentation

- Vollständige REST-API-Doku für GitHub:
  - [docs/CLOUD_API.md](docs/CLOUD_API.md)
- Java Plugin-SDK Doku für GitHub:
  - [docs/JAVA_CLOUD_API.md](docs/JAVA_CLOUD_API.md)

---

## Security Modell

- Rollenbasiert:
  - `VIEWER`: read-only Endpoints
  - `ADMIN`: mutierende Endpoints
- WebSocket Auth:
  - `X-API-Key` Header oder `?token=...`
- Rate Limit aktiv
- Key Rotation über API verfügbar

---

## CI

GitHub Actions Workflow:
- Smoke Compile
- Test Run

Datei:
- `.github/workflows/ci.yml`

---

## Troubleshooting

- **Smoke-Compile Fehler `illegal character: '\ufeff'`**
  - Ursache: UTF-8 BOM am Dateianfang (z. B. Java/YAML).
  - Fix: Datei ohne BOM speichern (UTF-8 no BOM).

- **`mvn` nicht gefunden**
  - Maven installieren und im PATH verfügbar machen.

- **API 401**
  - Prüfen, ob `X-API-Key` gesetzt ist und gültiger Key genutzt wird.

- **TLS aktiviert, Server startet nicht**
  - Keystore Pfad/Passwort/Typ prüfen.

- **`Address already in use` beim API-Start**
  - API nutzt Port-Fallback + Retry im Bereich ab konfiguriertem Port.
  - Im Startup-Log den effektiv gebundenen API-Port prüfen.

- **Proxy-Startfehler `Could not bind to host /0.0.0.0:25577`**
  - Ursache ist meist ein hängender Altprozess oder ein paralleler Neustart.
  - Nutze `restartstatus` zur Live-Diagnose von Restart-Locks/Retry-Zählern.
  - Das System nutzt jetzt Restart-Guards (Port-Check + Backoff + Locking), um Bind-Races zu minimieren.

- **Player kann Group nicht joinen**
  - Runtime-Enforcer prüft `cloud.join` und Group-Join Permissions.

- **`bungeecord.jar` / `spigot.jar` oder Templates fehlen**
  - Beim Serverstart läuft ein Setup-Preflight:
  - fehlende Template-Ordner werden angelegt
  - fehlende JARs werden aus `templates*`, `templates_backup`, `jars` oder Projektroot nachgezogen

---

## Lizenz

Interne Entwicklung / projektspezifisch.



