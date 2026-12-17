package org.telegram.cogram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.graphics.Canvas;
import android.graphics.RectF;
import android.os.Build;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import org.telegram.messenger.LiteMode;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.Components.blur3.DownscaleScrollableNoiseSuppressor;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;
import org.telegram.ui.Components.blur3.source.BlurredBackgroundSourceRenderNode;

import java.util.ArrayList;

/** What the main tab bar's glass shows of a page: the strip of the page that the bar covers, blurred. */
@RequiresApi(api = Build.VERSION_CODES.S)
final class TabGlass {

    private final DownscaleScrollableNoiseSuppressor suppressor = new DownscaleScrollableNoiseSuppressor();
    private final BlurredBackgroundSourceRenderNode source = new BlurredBackgroundSourceRenderNode(null);
    private final ArrayList<RectF> positions = new ArrayList<>();

    private TabGlass() {
        positions.add(new RectF());
    }

    /** Null where Android cannot blur; the bar is of one color there. */
    @Nullable
    static TabGlass create() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? new TabGlass() : null;
    }

    /** Takes the strip of the page's last covered pixels again; to be called as the page draws or scrolls. */
    void update(View page, int covered, int background, IBlur3Capture capture) {
        final int width = page.getMeasuredWidth();
        final int height = page.getMeasuredHeight();
        if (width <= 0 || height <= 0 || covered <= 0 || source.inRecording()) {
            return;
        }
        final boolean blur = SharedConfig.chatBlurEnabled();
        if (blur) {
            final RectF strip = positions.get(0);
            strip.set(0, height - covered, width, height);
            // A strong blur reaches past the strip's edges, as on Telegram's own pages.
            strip.inset(0, LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS) ? 0 : -dp(48));
            suppressor.setupRenderNodes(positions, 1);
            suppressor.invalidateResultRenderNodes(capture, width, height);
        }
        final Canvas canvas = source.beginRecording(width, height);
        canvas.drawColor(background);
        if (blur) {
            suppressor.draw(canvas, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);
        }
        source.endRecording();
    }

    void onScrolled(int dx, int dy) {
        suppressor.onScrolled(dx, dy);
    }

    BlurredBackgroundSourceRenderNode source() {
        return source;
    }
}
