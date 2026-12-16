import com.letta.mobile.data.transport.iroh.IrohChannelTransport;
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame;
import com.letta.mobile.data.voice.host.client.LiveVoiceStream;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Base64;
import kotlinx.coroutines.flow.FlowCollector;

/** Minimal authenticated voice-route probe; never prints the bearer token. */
public class VoiceProbe {
    interface SuspendCall { Object invoke(Continuation<Object> continuation); }
    static Object await(SuspendCall call) throws Exception {
        return kotlinx.coroutines.BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE,
            (scope, continuation) -> call.invoke(continuation));
    }

    static String text(JsonObject object, String field) {
        return ((kotlinx.serialization.json.JsonPrimitive)object.get(field)).getContent();
    }

    public static void main(String[] args) throws Exception {
        JsonObject scope = (JsonObject)Json.Default.parseToJsonElement(Files.readString(Path.of(args[1])));
        String agent = text(scope, "agent_id"), conversation = text(scope, "conversation_id");
        IrohChannelTransport transport = new IrohChannelTransport();
        LiveVoiceStream[] opened = {null};
        String[] callId = {null};
        try {
            await(k -> transport.connect(args[0], System.getenv("LETTA_IROH_AUTH_TOKEN"), "voice-proof", "proof-1", k));
            AppServerInboundFrame.AdminRpcResponse hydrated = (AppServerInboundFrame.AdminRpcResponse)
                await(k -> transport.adminRpc("message.list", "/v1/conversations/" + conversation +
                    "/messages?limit=8&order=desc", null, k));
            System.out.println("conversation hydrated=" + hydrated.getSuccess() + " error=" + hydrated.getError());
            if (!hydrated.getSuccess()) throw new IllegalStateException("source chat hydration refused");
            if (hydrated.getResult() == null || !hydrated.getResult().toString().contains("For our travel plan"))
                throw new IllegalStateException("selected source chat does not contain the synthetic seed");
            AppServerInboundFrame.AdminRpcResponse selected = (AppServerInboundFrame.AdminRpcResponse)
                await(k -> transport.adminRpc("voice.v2.device.select", "", "{\"takeover\":false}", k));
            System.out.println("device selected=" + selected.getSuccess() + " error=" + selected.getError());
            String target = "{\"target\":{\"agent_id\":\"" + agent + "\",\"focus\":{\"agent_id\":\"" + agent +
                "\",\"conversation_id\":\"" + conversation + "\"}}}";
            AppServerInboundFrame.AdminRpcResponse started = (AppServerInboundFrame.AdminRpcResponse)
                await(k -> transport.adminRpc("voice.v2.live.start", "", target, k));
            System.out.println("call started=" + started.getSuccess() + " error=" + started.getError());
            if (!started.getSuccess()) throw new IllegalStateException("live start refused");
            callId[0] = text((JsonObject) started.getResult(), "call_id");
            LiveVoiceStream stream = (LiveVoiceStream)await(k -> transport.openLiveVoiceStream("/letta/voice-live/1", k));
            if (stream == null) throw new IllegalStateException("live stream unavailable");
            opened[0] = stream;
            AtomicBoolean ready = new AtomicBoolean(), done = new AtomicBoolean();
            AtomicBoolean speechStarted = new AtomicBoolean();
            AtomicInteger prematurePackets = new AtomicInteger();
            Path output = Path.of(args[3]);
            Thread receiver = Thread.ofVirtual().start(() -> {
                try {
                    await(k -> stream.getFrames().collect((FlowCollector<String>)(frame, c) -> {
                        try {
                            JsonObject event = (JsonObject)Json.Default.parseToJsonElement(frame);
                            String type = text(event, "type");
                            if (type.equals("session.created")) ready.set(true);
                            if (type.equals("response.audio.delta")) {
                                if (!speechStarted.get()) prematurePackets.incrementAndGet();
                                byte[] bytes = Base64.getDecoder().decode(text(event, "delta"));
                                synchronized (output) { Files.write(output, bytes, java.nio.file.StandardOpenOption.CREATE,
                                    java.nio.file.StandardOpenOption.APPEND); }
                            }
                            if (type.equals("response.audio.done")) done.set(true);
                        } catch (Exception e) { throw new RuntimeException(e); }
                        return kotlin.Unit.INSTANCE;
                    }, k));
                } catch (Exception e) { System.err.println("stream stopped: " + e.getClass().getSimpleName()); }
            });
            for (int n = 0; n < 100 && !ready.get(); n++) Thread.sleep(100);
            if (!ready.get()) throw new IllegalStateException("session.created missing");
            await(k -> stream.send("{\"type\":\"session.update\",\"session\":{\"turn_detection\":{\"type\":\"server_vad\"}}}", k));
            Thread.sleep(1000);
            speechStarted.set(true);
            for (String chunk : Files.readAllLines(Path.of(args[2]))) {
                await(k -> stream.send("{\"type\":\"input_audio_buffer.append\",\"audio\":\"" + chunk + "\"}", k));
                Thread.sleep(480);
            }
            for (int n = 0; n < 250 && !done.get(); n++) Thread.sleep(100);
            System.out.println("audio.done=" + done.get() + " pre_speech_packets=" + prematurePackets.get() +
                " answer.bytes=" + (Files.exists(output) ? Files.size(output) : 0));
            if (!done.get() || !Files.exists(output) || Files.size(output) == 0 || prematurePackets.get() != 0)
                throw new IllegalStateException("trial audio or silent-opening validity failed");
            receiver.interrupt();
        } finally {
            if (callId[0] != null) await(k -> transport.adminRpc("voice.v2.live.end", "",
                "{\"call_id\":\"" + callId[0] + "\",\"reason\":\"user\"}", k));
            if (opened[0] != null) await(opened[0]::close);
            await(transport::disconnect);
        }
    }
}
