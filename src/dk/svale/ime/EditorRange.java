package dk.svale.ime;

import android.os.Build;
import android.view.inputmethod.*;

/** A bounded editor snapshot. Never infer an absolute selection from a truncated prefix. */
final class EditorRange {
    final int start,end;
    final String left,selection,right;

    private EditorRange(CharSequence text,int offset,int a,int b,int radius){
        int lo=Math.min(a,b),hi=Math.max(a,b);
        start=offset+lo;end=offset+hi;
        left=text.subSequence(Math.max(0,lo-radius),lo).toString();
        selection=text.subSequence(lo,hi).toString();
        right=text.subSequence(hi,Math.min(text.length(),hi+radius)).toString();
    }

    static EditorRange read(InputConnection ic,int radius){
        if(ic==null)return null;
        if(Build.VERSION.SDK_INT>=31){
            SurroundingText s=ic.getSurroundingText(radius,radius,0);
            if(s!=null&&s.getOffset()>=0)
                return from(s.getText(),s.getOffset(),s.getSelectionStart(),s.getSelectionEnd(),radius);
        }
        ExtractedTextRequest req=new ExtractedTextRequest();
        req.hintMaxChars=2*radius+128;
        ExtractedText e=ic.getExtractedText(req,0);
        return e==null?null:from(e.text,e.startOffset,e.selectionStart,e.selectionEnd,radius);
    }
    private static EditorRange from(CharSequence text,int offset,int a,int b,int radius){
        if(text==null||offset<0||a<0||b<0||Math.max(a,b)>text.length()||Math.abs(a-b)>4096)return null;
        return new EditorRange(text,offset,a,b,radius);
    }
}
