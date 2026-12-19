package de.kallifabio.cloud.libs;

import com.esotericsoftware.kryo.Kryo;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * Einzige Stelle, an der die Netzwerk-Klassen registriert werden. Master und Wrapper muessen dieselbe
 * Reihenfolge benutzen (Kryo vergibt die IDs danach). Neue Klassen immer ANS ENDE.
 *
 * {@code registrationRequired} ist an: ohne das koennte jeder, der den TCP-Port erreicht, beliebige Klassen
 * des Classpaths deserialisieren lassen - noch bevor er sich als Wrapper ausgewiesen hat.
 */
public final class KryoRegistry {

    private KryoRegistry() {
    }

    public static void register(Kryo kryo) {
        kryo.setReferences(false);
        kryo.setRegistrationRequired(true);

        kryo.register(HashMap.class);
        kryo.register(ArrayList.class);
        kryo.register(String[].class);
        kryo.register(Message.ServerStatusMessage.class);
        kryo.register(Message.ServerListRequest.class);
        kryo.register(Message.ServerListResponse.class);
        kryo.register(Message.ServerInfo.class);
        kryo.register(Message.ServerCommand.class);
        kryo.register(Message.PluginHeartbeat.class);
        kryo.register(Message.WrapperRegister.class);
        kryo.register(Message.WrapperRegisterAck.class);
        kryo.register(Message.WrapperHeartbeat.class);
        kryo.register(Message.WrapperCommand.class);
        kryo.register(Message.Ping.class);
        kryo.register(Message.Pong.class);
        kryo.register(Message.ServerMetrics.class);
        kryo.register(Message.ServerLoadUpdate.class);
        kryo.register(Message.PlayerJoinRequest.class);
        kryo.register(Message.PlayerJoinResponse.class);
        kryo.register(Message.PlayerConnectRequest.class);
        kryo.register(Message.PlayerConnectResponse.class);
        kryo.register(Message.PlayerTransfer.class);
        kryo.register(Message.QueueUpdate.class);
        kryo.register(Message.QueueKeepAlive.class);
        kryo.register(Message.ServerLog.class);
        kryo.register(Message.PermissionSync.class);
        kryo.register(Message.PlayerNotification.class);
        kryo.register(Message.ClusterSync.class);
        kryo.register(Message.ClusterHeartbeat.class);
        kryo.register(Message.MasterElection.class);
        kryo.register(Message.ScalingDecision.class);
        kryo.register(Message.ResourceRequest.class);
        kryo.register(Message.HealthCheck.class);
        kryo.register(Message.Alert.class);
        kryo.register(Message.TemplateSyncRequest.class);
        kryo.register(Message.TemplateSyncResponse.class);
        kryo.register(Message.ConfigUpdate.class);
        kryo.register(Message.BackupRequest.class);
        kryo.register(Message.RestoreRequest.class);
        kryo.register(Message.PerformanceProfile.class);
        kryo.register(Message.CrossMasterRequest.class);
        kryo.register(Message.CrossMasterResponse.class);
        kryo.register(Message.DatabaseSync.class);
        kryo.register(Message.APIRequest.class);
        kryo.register(Message.APIResponse.class);
        kryo.register(Message.WrapperTask.class);
        kryo.register(Message.WrapperTaskResult.class);
        kryo.register(byte[].class);
    }
}
