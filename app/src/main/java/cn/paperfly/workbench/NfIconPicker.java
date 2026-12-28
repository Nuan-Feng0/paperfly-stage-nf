package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** 只做一件事：让用户从相册挑一张图，把 Uri 交回调用方。 */
public final class NfIconPicker extends Activity {
    private static final int REQUEST_PICK = 0x4e46;
    private static Picker pending;

    interface Picker { void picked(Uri uri); }

    static void pick(Activity host, Picker picker) {
        pending = picker;
        try {
            host.startActivity(new Intent(host, NfIconPicker.class));
        } catch (RuntimeException error) {
            pending = null;
        }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) return;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, REQUEST_PICK);
        } catch (RuntimeException unavailable) {
            pending = null;
            finish();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Picker picker = pending;
        pending = null;
        if (picker != null && result == RESULT_OK && data != null && data.getData() != null) {
            picker.picked(data.getData());
        }
        finish();
    }
}
