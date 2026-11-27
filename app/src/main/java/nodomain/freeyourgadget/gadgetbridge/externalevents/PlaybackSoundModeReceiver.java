/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.externalevents;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Declared in the manifest, so players can find Gadgetbridge with
/// PackageManager.queryBroadcastReceivers and send explicit broadcasts.
/// See {@link PlaybackSoundModes} for the protocol.
public class PlaybackSoundModeReceiver extends BroadcastReceiver {
    private static final Logger LOG = LoggerFactory.getLogger(PlaybackSoundModeReceiver.class);

    @Override
    public void onReceive(final Context context, final Intent intent) {
        final String action = intent.getAction();
        if (action == null) return;
        final String replyTo = intent.getStringExtra(PlaybackSoundModes.EXTRA_REPLY_TO);
        PlaybackSoundModes.rememberReplyTo(replyTo);

        switch (action) {
            case PlaybackSoundModes.ACTION_STATUS_REQUEST:
                PlaybackSoundModes.sendStatus(context, replyTo, "request");
                break;
            case PlaybackSoundModes.ACTION_PLAYBACK: {
                final int protocol = intent.getIntExtra(PlaybackSoundModes.EXTRA_PROTOCOL, 0);
                if (protocol < 1) {
                    LOG.warn("Playback sound mode without protocol version");
                    return;
                }
                final PlaybackSoundModes.Mode mode = PlaybackSoundModes.Mode.parse(
                        intent.getStringExtra(PlaybackSoundModes.EXTRA_MODE));
                if (mode == null) {
                    LOG.warn("Unknown playback sound mode {}",
                            intent.getStringExtra(PlaybackSoundModes.EXTRA_MODE));
                    return;
                }
                String state = intent.getStringExtra(PlaybackSoundModes.EXTRA_STATE);
                if (state == null) state = "unknown";
                final int changed = PlaybackSoundModes.apply(mode, state);
                LOG.debug("Playback {} asked for {}, {} device(s) changed", state, mode, changed);
                PlaybackSoundModes.sendStatus(context, replyTo, "applied");
                break;
            }
            default:
                LOG.warn("Unexpected action {}", action);
        }
    }
}
