package dk.svale.ime;

import android.view.*;
import android.widget.*;
import java.util.*;

final class EmojiPanel extends KeyPanel {
    private static final String[] GROUP={"Recently used","Smileys & Emotion","People & Body","Animals & Nature",
        "Food & Drink","Travel & Places","Activities","Objects","Symbols","Flags"};
    private static final String[] GLYPH={"cat_recent","cat_smiley","cat_people","cat_nature",
        "cat_food","cat_travel","cat_activity","cat_objects","cat_symbols","cat_flags"};
    private final TextView title,empty;
    private final ImageButton searchButton,erase;
    private final LinearLayout tabs;
    private final ImageButton[] categories=new ImageButton[GROUP.length];
    private final LinearLayout letters;
    private final LinearLayout modeBar;
    private final ArrayList<String> recent=new ArrayList<>();
    private final List<EmojiCatalog.Entry> visible=new ArrayList<>();
    private List<EmojiCatalog.Entry> all=Collections.emptyList();
    private final GridView grid;
    private int group;
    private boolean searching,repeating,repeated;
    private String query="";
    private final Runnable repeatDelete=new Runnable(){
        public void run(){
            if(!active()||searching||!repeating)return;
            repeated=true;
            board.buzz();ime.tap("del");
            postDelayed(this,70);
        }
    };

    EmojiPanel(Board b){
        super(b);
        String saved=ime.privateField?"":ime.prefs.getString("emojiRecent","");
        if(!saved.isEmpty())Collections.addAll(recent,saved.split(" "));
        group=recent.isEmpty()?1:0;
        LinearLayout top=header();
        title=heading(top,"");fit(title,16);
        searchButton=icon(top,"search","Search",()->search(!searching));
        erase=icon(top,"del","Backspace",()->{
            if(searching){query="";filter();}
            else if(!repeated)ime.tap("del");
            repeated=false;
        });
        erase.setOnTouchListener((v,e)->{
            if(searching)return false;
            int a=e.getActionMasked();
            if(a==MotionEvent.ACTION_DOWN){
                repeated=false;repeating=true;postDelayed(repeatDelete,board.holdDelay);
            }else if(a==MotionEvent.ACTION_UP||a==MotionEvent.ACTION_CANCEL){
                repeating=false;removeCallbacks(repeatDelete);
            }
            return false;
        });

        // Fit all category tabs across 100% width with crisp monochrome vector glyphs (zero scroll clipping).
        tabs=row(dp(b.landscape?34:40));
        tabs.setPadding(dp(2),0,dp(2),0);
        for(int i=ime.privateField?1:0;i<GROUP.length;i++){
            int category=i;
            ImageButton t=new ImageButton(ime);
            t.setPadding(0,0,0,0);t.setScaleType(ImageView.ScaleType.CENTER);
            t.setContentDescription(GROUP[i]);
            t.setFocusable(true);
            t.setOnClickListener(v->{if(active()){board.buzz();group=category;filter();}});
            LayoutParams lp=new LayoutParams(0,-1,1);
            lp.setMargins(dp(1),dp(2),dp(1),dp(2));
            tabs.addView(t,lp);
            categories[i]=t;
        }

        grid=new GridView(ime);grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(44));grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setAdapter(adapter);grid.setOnItemClickListener((v,cell,i,id)->insert(visible.get(i)));
        addView(grid,new LayoutParams(-1,0,1));
        empty=label("Loading emoji…",15,b.muted);addView(empty,new LayoutParams(-1,0,1));grid.setEmptyView(empty);

        letters=searchKeys(this::filterKey);
        if(ime.personalField()){
            modeBar=row(dp(b.landscape?32:36));
            modeBar.setPadding(dp(4),dp(1),dp(4),dp(2));
            TextView emojiTab=button(modeBar,"Emoji",0,()->{});
            TextView gifTab=button(modeBar,"GIF",0,()->ime.tap("gifs"));
            TextView stickerTab=button(modeBar,"Stickers",0,()->ime.tap("stickers"));
            tab(emojiTab,true);
            tab(gifTab,false);
            tab(stickerTab,false);
        }else modeBar=null;
        EmojiCatalog.open(ime.getApplicationContext(),entries->{
            all=entries;
            if(ime.started)filter();
        });
    }

    @Override protected void onDetachedFromWindow(){
        repeating=false;removeCallbacks(repeatDelete);
        super.onDetachedFromWindow();
    }

    private void insert(EmojiCatalog.Entry item){
        if(!active()||!ime.insertLiteral(item.symbol))return;
        board.buzz();
        EmojiHints.remember(ime,recent,item.symbol);
    }
    @Override void navigateBack(){
        if(searching)search(false);else super.navigateBack();
    }
    private void search(boolean enabled){
        searching=enabled;query="";repeating=false;removeCallbacks(repeatDelete);
        searchIcon(searchButton,enabled);
        erase.setImageDrawable(new Glyph(searching?"close":"del",dp(21),board.ink));
        erase.setContentDescription(searching?"Clear emoji search":"Backspace");
        tabs.setVisibility(enabled?GONE:VISIBLE);letters.setVisibility(enabled?VISIBLE:GONE);
        if(modeBar!=null)modeBar.setVisibility(enabled?GONE:VISIBLE);
        filter();
    }
    private void filterKey(String key){
        if(key.isEmpty())query=query.substring(0,Math.max(0,query.length()-1));
        else if(query.length()<32)query+=key;
        filter();
    }
    private void filter(){
        title.setText(searching?(query.isEmpty()?"Search emoji":query):GROUP[group]);
        if(searching){
            erase.setEnabled(!query.isEmpty());erase.setAlpha(query.isEmpty()?.4f:1f);
        }else{
            erase.setEnabled(true);erase.setAlpha(1f);
            int iconSize=dp(board.landscape?17:19);
            for(int i=0;i<categories.length;i++){
                ImageButton t=categories[i];
                if(t==null)continue;
                boolean selected=i==group;
                t.setSelected(selected);
                t.setImageDrawable(new Glyph(GLYPH[i],iconSize,selected?board.accent:board.muted));
                background(t,selected?board.tint:board.panel,16);
            }
        }
        visible.clear();
        if(!searching&&group==0){
            for(String symbol:recent)for(EmojiCatalog.Entry item:all)
                if(symbol.equals(item.symbol)){visible.add(item);break;}
        }else for(EmojiCatalog.Entry item:all)
            if(searching?item.search.contains(query):item.group==group)visible.add(item);
        empty.setText(all.isEmpty()?"Emoji unavailable":searching?"No matches":"Choose an emoji to see it here");
        adapter.notifyDataSetChanged();grid.setSelection(0);
    }
    private final BaseAdapter adapter=new BaseAdapter(){
        public int getCount(){return visible.size();}
        public Object getItem(int i){return visible.get(i);}
        public long getItemId(int i){return i;}
        public View getView(int i,View view,ViewGroup parent){
            TextView t=view==null?label("",26,board.ink):(TextView)view;
            if(view==null){
                t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP,27);
                t.setLayoutParams(new AbsListView.LayoutParams(-1,dp(45)));
            }
            EmojiCatalog.Entry item=visible.get(i);
            t.setText(item.symbol);t.setContentDescription(item.name);
            return t;
        }
    };
}
