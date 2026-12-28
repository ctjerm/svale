package dk.svale.ime;

import android.content.ClipDescription;
import android.graphics.drawable.*;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** Gboard-style unified animated GIF & Sticker drawer (local offline + optional Svale Media IPC). */
final class StickerPanel extends KeyPanel {
    private static final ExecutorService mediaPool=Executors.newFixedThreadPool(3);
    private static final String[] QUICK_TAGS={"Trending","Haha","Love","Yes","No","Wow","Sad","Party","Thanks"};

    private final boolean gifMode;
    private final TextView title,empty,setupNote,setupAction;
    private final LinearLayout setupBox,chipRow,letters,modeBar;
    private final HorizontalScrollView chipScroll;
    private final ImageButton searchBtn,clearSearchBtn;
    private final GridView grid;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final LruCache<String,Drawable> drawables=new LruCache<String,Drawable>(28){
        @Override protected void entryRemoved(boolean evicted,String key,Drawable oldVal,Drawable newVal){
            if(oldVal instanceof AnimatedImageDrawable)((AnimatedImageDrawable)oldVal).stop();
        }
    };
    private final Set<String> inflight=Collections.synchronizedSet(new HashSet<>());

    private MediaBridge.Status bridgeStatus;
    private boolean searching,loadingOnline,loadingMore;
    private String query="",nextPos="",onlineError="",activeChip="Trending";
    // Sub-views: "online", "recent", "saved", "favorites"
    private String subTab;
    private final List<Tile> visible=new ArrayList<>();
    private volatile int revision;
    private final Runnable debouncedSearch=()->loadOnline(false);

    private static final class Tile {
        final String key,title,mime;
        final Sticker local;
        final MediaBridge.Item online;
        Tile(Sticker s){
            key="L_"+s.id;title=s.label;mime=s.mime;local=s;online=null;
        }
        Tile(MediaBridge.Item o){
            key="O_"+o.id;title=o.title;mime=o.mime;local=null;online=o;
        }
    }

    StickerPanel(Board b,boolean gifMode){
        super(b);
        this.gifMode=gifMode;
        bridgeStatus=MediaBridge.status(ime);
        subTab=bridgeStatus.ready?"online":"saved";

        // 1. Top bar: ABC | Title/Search | Search toggle | Settings
        LinearLayout top=header();
        title=heading(top,"");fit(title,15);
        clearSearchBtn=icon(top,"close","Clear search",()->{query="";onQueryChanged();});
        clearSearchBtn.setVisibility(GONE);
        searchBtn=icon(top,"search","Search",()->toggleSearch(!searching));
        icon(top,"prefs","Settings",()->Home.openTools(ime));

        // 2. Category / quick-tag strip
        chipScroll=new HorizontalScrollView(ime);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipRow=new LinearLayout(ime);
        chipRow.setBaselineAligned(false);
        chipRow.setPadding(dp(2),0,dp(2),0);
        chipScroll.addView(chipRow);
        addView(chipScroll,new LayoutParams(-1,dp(b.landscape?34:40)));

        // 3. Optional setup / unsupported banner
        setupBox=new LinearLayout(ime);
        setupBox.setOrientation(VERTICAL);
        setupBox.setGravity(Gravity.CENTER);
        setupBox.setPadding(dp(16),dp(10),dp(16),dp(10));
        setupBox.setVisibility(GONE);
        setupNote=label("",13,b.muted);
        setupNote.setSingleLine(false);setupNote.setGravity(Gravity.CENTER);
        setupBox.addView(setupNote,new LayoutParams(-1,-2));
        setupAction=label("",14,b.deep);
        setupAction.setTypeface(b.medium);
        setupAction.setPadding(dp(16),dp(8),dp(16),dp(8));
        background(setupAction,b.accent,18);
        LayoutParams actLp=new LayoutParams(-2,-2);actLp.topMargin=dp(8);
        setupBox.addView(setupAction,actLp);
        addView(setupBox,new LayoutParams(-1,-2));

        // 4. Visual animated GridView (2 columns for GIFs, 3 for Stickers)
        grid=new GridView(ime);
        grid.setNumColumns(gifMode?2:3);
        grid.setHorizontalSpacing(dp(4));
        grid.setVerticalSpacing(dp(4));
        grid.setPadding(dp(4),dp(2),dp(4),dp(4));
        grid.setClipToPadding(false);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setAdapter(adapter);
        grid.setOnScrollListener(new AbsListView.OnScrollListener(){
            public void onScrollStateChanged(AbsListView v,int state){}
            public void onScroll(AbsListView v,int first,int count,int total){
                if("online".equals(subTab)&&!loadingOnline&&!loadingMore&&!nextPos.isEmpty()
                        &&total>0&&first+count>=total-4){
                    loadOnline(true);
                }
            }
        });
        addView(grid,new LayoutParams(-1,0,1));
        empty=label("",13,b.muted);
        empty.setSingleLine(false);empty.setPadding(dp(16),0,dp(16),0);
        addView(empty,new LayoutParams(-1,0,1));
        grid.setEmptyView(empty);

        // 5. Mini search keyboard (hidden until Search tapped)
        letters=searchKeys(key->{
            if(key.isEmpty())query=query.substring(0,Math.max(0,query.length()-1));
            else if(query.length()<40)query+=key;
            onQueryChanged();
        });

        // 6. Unified Gboard-style bottom mode bar: [ Emoji | GIF | Stickers ]
        modeBar=row(dp(b.landscape?32:36));
        modeBar.setPadding(dp(4),dp(1),dp(4),dp(2));
        TextView emojiTab=button(modeBar,"Emoji",0,()->ime.tap("emoji"));
        TextView gifTab=button(modeBar,"GIF",0,()->{if(!gifMode)ime.tap("gifs");});
        TextView stickerTab=button(modeBar,"Stickers",0,()->{if(gifMode)ime.tap("stickers");});
        tab(emojiTab,false);
        tab(gifTab,gifMode);
        tab(stickerTab,!gifMode);

        rebuildChips();
        refreshContent();
    }

    @Override void navigateBack(){
        if(searching){toggleSearch(false);}
        else super.navigateBack();
    }

    private void toggleSearch(boolean on){
        searching=on;query="";
        ui.removeCallbacks(debouncedSearch);
        searchIcon(searchBtn,on);
        clearSearchBtn.setVisibility(on?VISIBLE:GONE);
        chipScroll.setVisibility(on?GONE:VISIBLE);
        modeBar.setVisibility(on?GONE:VISIBLE);
        letters.setVisibility(on?VISIBLE:GONE);
        if(on&&bridgeStatus.ready)subTab="online";
        refreshContent();
    }

    private void onQueryChanged(){
        updateTitle();
        clearSearchBtn.setEnabled(!query.isEmpty());
        clearSearchBtn.setAlpha(query.isEmpty()?.4f:1f);
        if("online".equals(subTab)&&bridgeStatus.ready){
            ui.removeCallbacks(debouncedSearch);
            ui.postDelayed(debouncedSearch,320);
        }else{
            loadLocal();
        }
    }

    private void updateTitle(){
        if(searching){
            String hint=gifMode?"Search GIFs":"Search stickers";
            title.setText(query.isEmpty()?hint:query);
        }else{
            String label=gifMode?"GIFs":"Stickers";
            if("online".equals(subTab)&&bridgeStatus.ready&&!bridgeStatus.providerLabel.isEmpty()){
                label+=" · "+bridgeStatus.providerLabel;
            }
            title.setText(label);
        }
    }

    private void rebuildChips(){
        chipRow.removeAllViews();
        if(bridgeStatus.ready){
            for(String tag:QUICK_TAGS){
                boolean sel="online".equals(subTab)&&tag.equals(activeChip);
                addChip(tag,tag,sel,()->{
                    subTab="online";activeChip=tag;rebuildChips();refreshContent();
                });
            }
            addChip("Recent","Recent","recent".equals(subTab),()->{
                subTab="recent";rebuildChips();refreshContent();
            });
            addChip("★ Saved","Favorites","favorites".equals(subTab)||"saved".equals(subTab),()->{
                subTab="saved";rebuildChips();refreshContent();
            });
        }else{
            addChip("Saved","All","saved".equals(subTab),()->{subTab="saved";rebuildChips();refreshContent();});
            addChip("★","Favorites","favorites".equals(subTab),()->{subTab="favorites";rebuildChips();refreshContent();});
            addChip("Recent","Recent","recent".equals(subTab),()->{subTab="recent";rebuildChips();refreshContent();});
            addChip("Online GIFs","Online GIFs","online".equals(subTab),()->{subTab="online";rebuildChips();refreshContent();});
        }
    }

    private void addChip(String label,String desc,boolean selected,Runnable onClick){
        TextView t=label(label,13,selected?board.accent:board.muted);
        t.setTypeface(board.medium);
        t.setContentDescription(desc);
        t.setPadding(dp(12),0,dp(12),0);
        t.setFocusable(true);
        t.setOnClickListener(v->{if(active()){board.buzz();onClick.run();}});
        tab(t,selected);
        LayoutParams lp=new LayoutParams(-2,-1);
        lp.setMargins(dp(2),dp(2),dp(2),dp(2));
        chipRow.addView(t,lp);
    }

    private void refreshContent(){
        updateTitle();
        setupBox.setVisibility(GONE);
        if(!ime.personalField()){
            visible.clear();adapter.notifyDataSetChanged();return;
        }
        if("online".equals(subTab)){
            if(!bridgeStatus.ready){
                visible.clear();adapter.notifyDataSetChanged();
                showCompanionSetup();
                return;
            }
            loadOnline(false);
        }else{
            loadLocal();
        }
    }

    private void showCompanionSetup(){
        setupBox.setVisibility(VISIBLE);
        if(bridgeStatus.installed){
            setupNote.setText(bridgeStatus.message);
            setupAction.setText("Open Svale Media");
            setupAction.setOnClickListener(v->MediaBridge.openCompanion(ime));
        }else{
            setupNote.setText("Install the optional Svale Media companion app for live online GIF & sticker search while keeping Svale 100% offline.");
            setupAction.setText("Import local / Create sticker");
            setupAction.setOnClickListener(v->Home.openTools(ime));
        }
        empty.setText("");
    }

    private void loadLocal(){
        int ticket=++revision;
        visible.clear();
        String q=query.toLowerCase(Locale.ROOT).trim();
        if("recent".equals(subTab)){
            for(Sticker s:Sticker.recents(ime)){
                if(!q.isEmpty()&&!s.label.toLowerCase(Locale.ROOT).contains(q))continue;
                visible.add(new Tile(s));
            }
            empty.setText(q.isEmpty()?"GIFs and stickers you send appear here offline":"No matches");
        }else{
            List<Sticker> all=Sticker.all(ime);
            for(Sticker s:all){
                if("favorites".equals(subTab)&&!s.favorite)continue;
                if(!q.isEmpty()&&!s.label.toLowerCase(Locale.ROOT).contains(q))continue;
                visible.add(new Tile(s));
            }
            if(visible.isEmpty()){
                empty.setText(all.isEmpty()
                    ?"No saved images yet. Tap ⚙ to import GIFs, ZIP packs, or create custom stickers."
                    :q.isEmpty()?"No favorites yet. Tap ☆ on any saved image.":"No matches");
            }
        }
        adapter.notifyDataSetChanged();
        grid.setSelection(0);
        if(!supportsMedia(ime.getCurrentInputEditorInfo())&&!visible.isEmpty()){
            setupBox.setVisibility(VISIBLE);
            setupNote.setText("This app does not accept GIFs or stickers here.");
            setupAction.setVisibility(GONE);
        }else setupAction.setVisibility(VISIBLE);
    }

    private void loadOnline(boolean append){
        if(!bridgeStatus.ready)return;
        final int ticket=append?revision:++revision;
        if(append)loadingMore=true;
        else{
            loadingOnline=true;nextPos="";onlineError="";
            visible.clear();
            empty.setText("Loading…");
            adapter.notifyDataSetChanged();
        }
        final String kind=gifMode?"gif":"sticker";
        final String searchQ=searching?query.trim():("Trending".equals(activeChip)?"":activeChip);
        final String pos=append?nextPos:"";
        final String lang=ime.mode==2?"da":"en";
        mediaPool.execute(()->{
            MediaBridge.Page page=MediaBridge.search(ime,kind,searchQ,pos,lang);
            ui.post(()->{
                if(!active()||ticket!=revision)return;
                loadingOnline=false;loadingMore=false;
                if(!page.error.isEmpty()){
                    onlineError=page.error;
                    if(!append){
                        empty.setText(onlineError);
                        setupBox.setVisibility(VISIBLE);
                        setupNote.setText(onlineError);
                        setupAction.setVisibility(VISIBLE);
                        setupAction.setText("Open Svale Media");
                        setupAction.setOnClickListener(v->MediaBridge.openCompanion(ime));
                    }
                    return;
                }
                nextPos=page.nextPos;
                for(MediaBridge.Item it:page.items)visible.add(new Tile(it));
                if(visible.isEmpty())empty.setText(searchQ.isEmpty()?"No trending items":"No matches");
                adapter.notifyDataSetChanged();
            });
        });
    }

    private boolean supportsMedia(EditorInfo editor){
        if(editor==null||editor.contentMimeTypes==null)return false;
        for(String t:editor.contentMimeTypes){
            if(t==null)continue;
            for(String supported:Sticker.TYPES)if(ClipDescription.compareMimeTypes(supported,t))return true;
        }
        return false;
    }

    private void onTapTile(Tile tile,View cell){
        if(!active()||!ime.personalField())return;
        board.buzz();
        if(tile.local!=null){
            if(!tile.local.insert(ime)){
                Toast.makeText(ime,"This field cannot accept that image",Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if(tile.online==null)return;
        if(!supportsMedia(ime.getCurrentInputEditorInfo())){
            Toast.makeText(ime,"This field does not accept GIFs or stickers",Toast.LENGTH_SHORT).show();
            return;
        }
        cell.setAlpha(.5f);
        final int ticket=revision;
        mediaPool.execute(()->{
            Sticker fetched=null;
            String err=null;
            try{
                fetched=MediaBridge.fetchMedia(ime,tile.online,false);
            }catch(IOException|RuntimeException ex){
                err=ex.getMessage();
            }
            final Sticker ready=fetched;
            final String fail=err;
            ui.post(()->{
                cell.setAlpha(1f);
                if(!active()||ticket!=revision)return;
                if(ready==null||!ready.insert(ime)){
                    Toast.makeText(ime,fail!=null?fail:"Could not insert media here",Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void onLongPressTile(Tile tile){
        if(!active()||!ime.personalField())return;
        board.buzzStrong();
        if(tile.online!=null){
            mediaPool.execute(()->{
                boolean ok=false;
                try{
                    Sticker saved=MediaBridge.fetchMedia(ime,tile.online,true);
                    saved.save(ime,saved.label,true);
                    ok=true;
                }catch(IOException|RuntimeException ignored){}
                final boolean done=ok;
                ui.post(()->Toast.makeText(ime,done?"Saved to offline library ★":"Could not save image",Toast.LENGTH_SHORT).show());
            });
        }else if(tile.local!=null&&tile.local.recent){
            LocalFiles.worker.execute(()->{
                boolean ok=false;
                try{tile.local.saveToLibrary(ime);ok=true;}
                catch(IOException|RuntimeException ignored){}
                final boolean done=ok;
                ui.post(()->Toast.makeText(ime,done?"Saved to offline library ★":"Could not save image",Toast.LENGTH_SHORT).show());
            });
        }
    }

    private final BaseAdapter adapter=new BaseAdapter(){
        public int getCount(){return visible.size();}
        public Object getItem(int i){return visible.get(i);}
        public long getItemId(int i){return i;}
        public View getView(int i,View convert,ViewGroup parent){
            FrameLayout cell;
            ImageView img;
            TextView star;
            if(convert==null){
                cell=new FrameLayout(ime);
                int h=dp(board.landscape?72:(gifMode?102:88));
                cell.setLayoutParams(new AbsListView.LayoutParams(-1,h));
                cell.setClipToOutline(true);
                cell.setBackground(surface(board.keyColor,12));

                img=new ImageView(ime);
                img.setScaleType(gifMode?ImageView.ScaleType.CENTER_CROP:ImageView.ScaleType.FIT_CENTER);
                if(!gifMode)img.setPadding(dp(6),dp(6),dp(6),dp(6));
                cell.addView(img,new FrameLayout.LayoutParams(-1,-1));

                star=label("",15,board.accent);
                star.setBackground(surface(board.panel&0xccffffff,12));
                FrameLayout.LayoutParams slp=new FrameLayout.LayoutParams(dp(28),dp(28),Gravity.TOP|Gravity.END);
                slp.setMargins(dp(4),dp(4),dp(4),dp(4));
                cell.addView(star,slp);
                cell.setTag(new View[]{img,star});
            }else{
                cell=(FrameLayout)convert;
                View[] refs=(View[])cell.getTag();
                img=(ImageView)refs[0];
                star=(TextView)refs[1];
            }

            Tile tile=visible.get(i);
            boolean allowed=tile.local!=null
                ?tile.local.supported(ime.getCurrentInputEditorInfo())
                :supportsMedia(ime.getCurrentInputEditorInfo());
            cell.setEnabled(allowed);
            cell.setAlpha(allowed?1f:.5f);
            cell.setContentDescription("Insert "+tile.title);
            cell.setOnClickListener(v->onTapTile(tile,cell));
            cell.setOnLongClickListener(v->{onLongPressTile(tile);return true;});

            if(tile.local!=null&&!tile.local.recent){
                star.setVisibility(VISIBLE);
                star.setText(tile.local.favorite?"★":"☆");
                star.setContentDescription((tile.local.favorite?"Unfavorite ":"Favorite ")+tile.local.label);
                star.setOnClickListener(v->{
                    if(ime.personalField()){
                        board.buzz();
                        tile.local.save(ime,tile.local.label,!tile.local.favorite);
                        loadLocal();
                    }
                });
            }else{
                star.setVisibility(GONE);
                star.setOnClickListener(null);
            }

            img.setTag(tile.key);
            Drawable cached=drawables.get(tile.key);
            if(cached!=null){
                img.setImageDrawable(cached);
                if(cached instanceof AnimatedImageDrawable)((AnimatedImageDrawable)cached).start();
            }else{
                img.setImageDrawable(null);
                requestThumb(tile,img,revision);
            }
            return cell;
        }
    };

    private void requestThumb(Tile tile,ImageView target,int ticket){
        if(!inflight.add(tile.key))return;
        int maxPx=dp(gifMode?180:140);
        Executor exec=tile.online!=null?mediaPool:LocalFiles.worker;
        exec.execute(()->{
            try{
                if(ticket!=revision)return;
                Drawable d=tile.online!=null
                    ?MediaBridge.loadThumb(ime,tile.online.id,maxPx)
                    :Sticker.loadAnimated(tile.local.file(ime),maxPx);
                if(d!=null){
                    drawables.put(tile.key,d);
                    ui.post(()->{
                        if(!active()||ticket!=revision)return;
                        if(tile.key.equals(target.getTag())){
                            target.setImageDrawable(d);
                            if(d instanceof AnimatedImageDrawable)((AnimatedImageDrawable)d).start();
                        }else adapter.notifyDataSetChanged();
                    });
                }
            }finally{inflight.remove(tile.key);}
        });
    }

    @Override protected void onDetachedFromWindow(){
        revision++;
        ui.removeCallbacks(debouncedSearch);
        drawables.evictAll();
        inflight.clear();
        super.onDetachedFromWindow();
    }
}
