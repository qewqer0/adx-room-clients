package io.chartroom.adxpatch;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import org.json.JSONObject;

final class RoomUiUpdates {
    private final SharedPreferences cache;
    private final PublicKey key;

    RoomUiUpdates(Context context) {
        cache = context.getSharedPreferences("adx.room-ui.v1", Context.MODE_PRIVATE);
        PublicKey trusted = null;
        try (InputStream input = context.getAssets().open("adx-room-ui.der")) {
            trusted = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(RoomClient.read(input, 2048)));
        } catch (Exception ignored) {
            // A base build without a valid publishing key still has a native room UI.
        }
        key = trusted;
    }

    RoomUi cached(String source) {
        try { return verify(new JSONObject(cache.getString(source, ""))); }
        catch (Exception unused) { return RoomUi.BUILTIN; }
    }

    Update fetch(RoomServerProfiles.Profile server) throws Exception {
        JSONObject envelope = new RoomClient(server.address, server.pin, 4000, 6000).roomUiEnvelope();
        return new Update(verify(envelope), envelope.toString());
    }

    void remember(String source, Update update) {
        cache.edit().putString(source, update.envelope).apply();
    }

    static final class Update {
        final RoomUi ui;
        final String envelope;

        Update(RoomUi ui, String envelope) {
            this.ui = ui;
            this.envelope = envelope;
        }
    }

    private RoomUi verify(JSONObject envelope) throws Exception {
        if (key == null) throw new IOException("客户端缺少界面发布公钥");
        byte[] payload = Base64.decode(envelope.getString("payload"), Base64.NO_WRAP);
        byte[] proof = Base64.decode(envelope.getString("signature"), Base64.NO_WRAP);
        if (payload.length == 0 || payload.length > 8192 || proof.length > 512) throw new IOException("界面包大小无效");
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initVerify(key);
        signer.update(payload);
        if (!signer.verify(proof)) throw new IOException("界面包签名校验失败");
        try { return RoomUi.decode(new JSONObject(new String(payload, StandardCharsets.UTF_8))); }
        catch (Exception malformed) { throw new IOException("界面包内容不受支持", malformed); }
    }
}
