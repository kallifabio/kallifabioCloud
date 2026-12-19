package de.kallifabio.cloud.libs;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KryoRegistryTest {

    private static Kryo kryo() {
        Kryo kryo = new Kryo();
        KryoRegistry.register(kryo);
        return kryo;
    }

    /** Jede Nachricht muss hin und zurueck gehen - sonst faellt eine vergessene Registrierung erst im Betrieb auf. */
    @Test
    void everyMessageClassSurvivesARoundTrip() throws Exception {
        int checked = 0;
        for (Class<?> type : Message.class.getDeclaredClasses()) {
            if (Modifier.isAbstract(type.getModifiers()) || type.isEnum() || type.isInterface()) {
                continue;
            }
            Object message = type.getDeclaredConstructor().newInstance();
            for (Field field : type.getFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (field.getType() == String.class) field.set(message, "x");
                else if (field.getType() == List.class) field.set(message, new ArrayList<>(List.of("x")));
                else if (field.getType() == Map.class) field.set(message, new HashMap<>(Map.of("k", "v")));
                else if (field.getType() == byte[].class) field.set(message, new byte[]{1});
            }
            Output out = new Output(4096, -1);
            kryo().writeClassAndObject(out, message);
            Object copy = kryo().readClassAndObject(new Input(out.toBytes()));
            assertEquals(type, copy.getClass(), type.getSimpleName());
            checked++;
        }
        assertTrue(checked >= 40, "expected all message classes, got " + checked);
    }

    @Test
    void unregisteredClassesAreRejected() {
        Output out = new Output(4096, -1);
        assertThrows(RuntimeException.class, () -> kryo().writeClassAndObject(out, new java.util.TreeMap<>()));
    }
}
