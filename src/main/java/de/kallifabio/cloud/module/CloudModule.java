package de.kallifabio.cloud.module;

/**
 * Basisklasse fuer Cloud-Module. Ein Modul ist ein JAR im Ordner {@code modules/} mit einer {@code module.json}:
 * <pre>
 * { "name": "MeinModul", "version": "1.0", "main": "com.example.MeinModul",
 *   "description": "...", "depends": ["AnderesModul"] }
 * </pre>
 * Module brauchen keine Aenderung am Core: Befehle, REST-Routen, Event-Listener und Timer werden ueber den
 * {@link ModuleContext} registriert und beim Deaktivieren automatisch wieder entfernt.
 */
public abstract class CloudModule {

    private ModuleContext context;

    final void attach(ModuleContext context) {
        this.context = context;
    }

    protected final ModuleContext context() {
        return context;
    }

    /** Wird aufgerufen, sobald der Master laeuft. Hier Befehle/Routen/Listener registrieren. */
    public abstract void onEnable() throws Exception;

    /** Optionales Aufraeumen. Registrierungen ueber den Context werden automatisch entfernt. */
    public void onDisable() throws Exception {
    }
}
