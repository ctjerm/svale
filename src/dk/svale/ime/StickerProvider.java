package dk.svale.ime;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;

/** Non-exported. Android grants the receiving editor a read URI for one chosen image. */
public final class StickerProvider extends ContentProvider {
    @Override public boolean onCreate(){return true;}
    @Override public String getType(Uri uri){
        Sticker image=Sticker.lookup(getContext(),uri);
        return image==null?null:image.mime;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        Sticker image=Sticker.lookup(getContext(),uri);
        if(!"r".equals(mode)||image==null)throw new FileNotFoundException("No readable sticker");
        return ParcelFileDescriptor.open(image.file(getContext()),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri,String[] columns,String selection,String[] args,String order){
        Sticker image=Sticker.lookup(getContext(),uri);
        if(image==null)return null;
        if(columns==null)columns=new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
        MatrixCursor cursor=new MatrixCursor(columns,1);
        MatrixCursor.RowBuilder row=cursor.newRow();
        for(String column:columns){
            if(OpenableColumns.SIZE.equals(column))row.add(image.file(getContext()).length());
            else if(OpenableColumns.DISPLAY_NAME.equals(column))row.add("Svale."+image.mime.substring(6));
            else row.add(null);
        }
        return cursor;
    }
    @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException();}
    @Override public int update(Uri uri,ContentValues values,String selection,String[] args){throw new UnsupportedOperationException();}
    @Override public int delete(Uri uri,String selection,String[] args){throw new UnsupportedOperationException();}
}
