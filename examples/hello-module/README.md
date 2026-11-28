# hello-module

Beispiel fuer ein Cloud-Modul (Befehl `hello`, Route `/api/v1/modules/HelloModule/stats`, Event-Listener, Timer).

```bash
./build.sh ../../target/CloudSystemTest.jar
cp hello-module.jar <cloud>/modules/
```
In der Cloud-Konsole:
```text
modules reload
modules list            # HelloModule steht dort als "nicht vertrauenswuerdig" mit SHA-256
modules trust HelloModule
hello
```

Wichtig: Ein Modul laeuft mit denselben Rechten wie die Cloud. `module.json` -> `capabilities`
begrenzt nur, welche Cloud-APIs ein Modul ueber den `ModuleContext` nutzen darf; es ist **kein**
JVM-Sandbox. Deshalb muss jedes JAR vor dem ersten Laden per `modules trust` freigegeben werden
(SHA-256, gilt nur fuer genau diese Datei). Nur Module aus Quellen vertrauen, die du selbst geprueft hast.
