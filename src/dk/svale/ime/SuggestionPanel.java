package dk.svale.ime;

import android.widget.LinearLayout;

/** A long-press opens explicit actions without accepting or removing a word. */
final class SuggestionPanel extends KeyPanel {
    SuggestionPanel(Board board,SuggestionRules.Offer item){
        super(board);
        LinearLayout header=header();
        heading(header,"“"+item.target+"”").setTextColor(board.accent);
        icon(header,"close","Cancel",this::back);
        if(!item.source.isEmpty()){
            String title=(item.undo?"Undo and block ":"Never change ")+item.source+" → "+item.target;
            fit(button(row(board.row),title,0,()->ime.rules.exclude(item,true)),15);
        }
        button(row(board.row),"Hide this suggestion",0,()->ime.rules.exclude(item,false));
        button(row(board.row),"Forget learned preference",0,()->ime.rules.forget(item));
        addView(label("Manage exclusions in Svale settings",12,board.muted),new LayoutParams(-1,0,1));
    }
}
