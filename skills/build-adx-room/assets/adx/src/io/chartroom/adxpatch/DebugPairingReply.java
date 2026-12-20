package io.chartroom.adxpatch;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

public final class DebugPairingReply extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!WirelessDebugAccess.PAIR_ACTION.equals(intent.getAction())) return;
        Bundle reply = RemoteInput.getResultsFromIntent(intent);
        CharSequence code = reply == null ? null : reply.getCharSequence(WirelessDebugAccess.CODE);
        if (code == null || code.length() > 24) return;
        PendingResult pending = goAsync();
        if (!WirelessDebugAccess.acceptReply(code.toString(), pending::finish)) pending.finish();
    }
}
