package dev.zakocoder.app;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import java.io.*;
import java.util.*;

/** Fixed private UUID directories in the test APK; never serves user files. */
public final class TransferDocumentsProvider extends DocumentsProvider {
    private File file(String id) {
        String[] parts = id.split("/", -1);
        if (parts.length != 2 || !UUID.fromString(parts[0]).toString().equals(parts[0]) ||
            parts[1].trim().isEmpty() || parts[1].equals(".") || parts[1].equals("..") || parts[1].contains("\\"))
            throw new IllegalArgumentException("Invalid fixture ID");
        File root = new File(getContext().getCacheDir(), "transfer-documents");
        return new File(new File(root, parts[0]), parts[1]);
    }
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"create-transfer-fixture".equals(method)) return super.call(method, arg, extras);
        if (Binder.getCallingUid() != android.os.Process.myUid()) throw new SecurityException("Fixture setup belongs to test APK");
        try {
            String id = createDocument(arg, "application/octet-stream", extras.getString("name"));
            String pkg = getContext().getPackageName();
            Uri uri = DocumentsContract.buildDocumentUri(pkg + ".transfer-documents", id);
            getContext().grantUriPermission(pkg.substring(0, pkg.length() - 5), uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            Bundle result = new Bundle(); result.putParcelable("uri", uri); return result;
        } catch (FileNotFoundException e) { throw new IllegalStateException(e); }
    }
    @Override public Cursor queryRoots(String[] projection) { return new MatrixCursor(new String[]{DocumentsContract.Root.COLUMN_ROOT_ID}); }
    @Override public Cursor queryChildDocuments(String parent, String[] projection, String order) throws FileNotFoundException { throw new FileNotFoundException("No tree fixture"); }
    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        File f = file(id); if (!f.isFile()) throw new FileNotFoundException("Fixture absent");
        MatrixCursor c = new MatrixCursor(new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_MIME_TYPE});
        c.addRow(new Object[]{id, f.getName(), DocumentsContract.Document.FLAG_SUPPORTS_RENAME |
            DocumentsContract.Document.FLAG_SUPPORTS_WRITE | DocumentsContract.Document.FLAG_SUPPORTS_DELETE,
            f.length(), "text/markdown"}); return c;
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }
    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        String actual = "commit-mismatch.md".equals(name) ? "rewritten.md" : name;
        String next = id.substring(0, id.indexOf('/')) + "/" + actual;
        File destination = file(next);
        if (destination.exists() || !file(id).renameTo(destination)) throw new FileNotFoundException("Fixture rename failed");
        return next;
    }
    @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        if (!UUID.fromString(parent).toString().equals(parent)) throw new IllegalArgumentException("Invalid fixture parent");
        String id = parent + "/" + name; File destination = file(id); destination.getParentFile().mkdirs();
        try { if (!destination.createNewFile()) throw new FileNotFoundException("Fixture exists"); }
        catch (IOException e) { throw new FileNotFoundException("Fixture creation failed"); }
        return id;
    }
    @Override public void deleteDocument(String id) throws FileNotFoundException {
        if (!file(id).delete()) throw new FileNotFoundException("Fixture deletion failed");
    }
}
