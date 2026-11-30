package dev.zakocoder.app;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import java.util.Arrays;

/** Java/Android only: test APK provider also runs outside the instrumentation class loader. */
public final class TransferControlProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"create-transfer-fixture".equals(method)) throw new IllegalArgumentException("Unknown fixture action");
        Context owner = getContext();
        String pkg = owner.getPackageName();
        if (!pkg.endsWith(".test")) throw new SecurityException("Test APK only");
        String target = pkg.substring(0, pkg.length() - 5);
        String[] callers = owner.getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (callers == null || !Arrays.asList(callers).contains(target)) throw new SecurityException("Test target only");
        long identity = Binder.clearCallingIdentity();
        try {
            return owner.getContentResolver().call(Uri.parse("content://" + pkg + ".transfer-documents"), method, arg, extras);
        } finally { Binder.restoreCallingIdentity(identity); }
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
}
