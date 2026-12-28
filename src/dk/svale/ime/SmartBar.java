package dk.svale.ime;

import android.view.inputmethod.InputConnection;
import android.widget.Toast;

/** Low-priority, explicit bar actions. Neither action runs the sentence reviewer. */
final class SmartBar {
    private static final int SAVE_PAUSE_MS=500;
    private final Keyboard ime;
    final SwipeHistory history;
    final TextShortcuts shortcuts;
    private String save="";
    private final Runnable revealSave=this::revealSave;
    private boolean predicting;
    private volatile long predictTicket;
    private String emoji="";
    private int emojiSlot=-1;
    SmartBar(Keyboard ime){this.ime=ime;history=new SwipeHistory(ime);shortcuts=new TextShortcuts(ime);}

    void reset(){
        predictTicket++;
        if(!save.isEmpty())ime.board.removeCallbacks(revealSave);
        save=emoji="";emojiSlot=-1;predicting=false;history.dismiss();shortcuts.reset();
    }
    private boolean eligible(){return ime.started&&!ime.confidential&&!ime.secret&&!ime.raw&&!ime.uri&&!ime.preview&&ime.ready();}
    boolean isPredicting(){return predicting;}
    int completionSlots(){return save.isEmpty()&&!shortcuts.showing()&&emojiSlot<0?3:2;}
    boolean slotBusy(int slot){return slot==emojiSlot||slot==2&&(!save.isEmpty()||shortcuts.showing());}

    void emoji(String text,int slot){
        if(!ime.prefs.getBoolean("emojiHints",false)||!ime.personalField()||ime.phraseUndo||
                !ime.earlier.isEmpty()||!save.isEmpty()||shortcuts.showing())return;
        String symbol=EmojiHints.symbol(text,ime.mode);
        if(symbol.isEmpty())return;
        emoji=symbol;emojiSlot=slot;
        ime.option(slot,symbol,"",0,"");ime.expected=Keyboard.tail(text);
    }

    private void insertEmoji(){
        String b=ime.before(),symbol=emoji;
        if(!ime.personalField()||!ime.valid(b)||!ime.atEnd(b)||!symbol.equals(EmojiHints.symbol(b,ime.mode)))return;
        String add=(b.endsWith(" ")?"":" ")+symbol;
        ime.clear();ime.resetSpan();
        if(ime.replace(0,add)){
            ime.events.expire();
            ime.setUndo(b,"",add);ime.renew();
            EmojiHints.remember(ime,null,symbol);
        }
        ime.board.invalidate();
    }

    void afterReview(){
        if(emojiSlot>=0&&!emoji.equals(EmojiHints.symbol(ime.expected,ime.mode))){
            ime.option(emojiSlot,"","",0,"");emojiSlot=-1;emoji="";
            ime.board.invalidate();
        }
    }

    private boolean wordEndsHere(){
        InputConnection ic=ime.getCurrentInputConnection();
        CharSequence after=ic==null?null:ic.getTextAfterCursor(1,0);
        if(after==null)return false;
        if(after.length()==0)return true;
        char c=after.charAt(0);
        return !Engine.letter(c)&&!Character.isDigit(c)&&c!='-'&&c!='_';
    }

    void offerSave(String typed,String stem){
        if(shortcuts.showing())return;
        if(!eligible()||Config.data.id(stem)!=0||!typed.matches("[A-Za-zÆØÅæøå]{2,23}")||!wordEndsHere())return;
        // Reserve the last slot now so a completion never turns into a save button.
        save=typed;
        ime.board.postDelayed(revealSave,SAVE_PAUSE_MS);
    }

    private boolean canSave(){
        if(save.isEmpty()||!eligible())return false;
        String b=ime.before();
        if(!ime.valid(b)||!Engine.prefix(b).equals(save)||!wordEndsHere())return false;
        CharSequence selection=ime.getCurrentInputConnection().getSelectedText(0);
        return selection==null||selection.length()==0;
    }
    private void revealSave(){
        if(ime.board.down!=null||ime.board.page!=0||!ime.captions[2].isEmpty()||!canSave())return;
        ime.option(2,"+ "+save,"",0,"");
        ime.events.suggestions(save,ime.captions);
        ime.board.invalidate();
    }
    private void saveWord(){
        if(!ime.captions[2].equals("+ "+save)||!canSave())return;
        String word=save;
        String list=ime.prefs.getString("vocabulary","");
        String[] words=list.isEmpty()?new String[0]:list.split("[,\\s]+");
        for(String saved:words)if(saved.equalsIgnoreCase(word))return;
        if(words.length>=128){
            Toast.makeText(ime,"Personal words is full. Remove a word in settings first.",Toast.LENGTH_SHORT).show();
            return;
        }
        ime.prefs.edit().putString("vocabulary",list.isEmpty()?word:list+", "+word).apply();
        V2Engine v2=Config.v2Snapshot(Config.data);
        Config.personal.recordWord(Config.data,v2==null?null:v2.lexicon(),word,true,true,false,false,ime.mode,V2Personal.nowMs());
        ime.events.wordSaved(word);
        ime.clear();ime.keepSpelling=true;ime.warm();
        Toast.makeText(ime,"Added to personal words",Toast.LENGTH_SHORT).show();
        ime.board.invalidate();
    }

    boolean choose(int slot){
        if(slot==emojiSlot){insertEmoji();return true;}
        if(slot==2&&shortcuts.showing()){shortcuts.expand();return true;}
        if(history.choose(slot))return true;
        if(slot==2&&!save.isEmpty()){saveWord();return true;}
        if(!predicting)return false;
        String add=ime.replacements[slot],b=ime.before();
        if(!eligible()||add.isEmpty()||!ime.valid(b)||!ime.atEnd(b))return true;
        ime.clear();ime.resetSpan();
        if(ime.replace(0,add)){
            ime.events.expire();
            ime.setUndo(b,"",add);ime.renew();
            if(ime.shift!=2)ime.shift=0;
            predict(b+add);
        }
        ime.board.invalidate();
        return true;
    }

    void predict(String text){
        if(!eligible()||text.isEmpty()||ime.phraseUndo)return;
        String separator=text.endsWith(" ")?"":" ";
        for(String label:ime.captions)if(!label.isEmpty())return;
        Engine e=Config.data;
        Engine.Context context=e.new Context(text);
        int prev=context.prev;
        if(prev==0){emoji(text,2);return;}
        InputConnection ic=ime.getCurrentInputConnection();
        CharSequence after=ic==null?null:ic.getTextAfterCursor(1,0);
        if(!Keyboard.endAfter(after))return;
        boolean english=ime.mode==1;
        boolean usedNeural=false;
        int[] neural=null;
        V2Engine v2=Config.v2Snapshot(e);
        if(v2!=null){
            neural=v2.cachedNextWords(text,ime.mode);
            usedNeural=neural!=null&&neural.length>0;
        }
        if(!usedNeural&&english){
            NextContext.State cached=ime.nextContextSnapshot();
            NextContext.Pool pool=Config.nextPool(e);
            if(cached!=null&&cached.hc8!=null&&pool!=null){
                neural=NextContext.predict(e,text,cached,pool,6);
                usedNeural=neural!=null&&neural.length>0;
            }
        }
        if(usedNeural){
            int slot=0;
            for(int id:neural){
                if(slot>=3)break;
                String raw=e.word[id];
                if(ime.rules.skip("",raw))continue;
                String word=ime.format(raw,ime.shift,text);
                ime.option(slot++,word,separator+word+" ",0,"");
            }
        }else{
            Engine.Picks top=new Engine.Picks(3);
            // Only visit the outgoing bigram edges already loaded for this word.
            for(int j=e.pairStart[prev];j<e.pairStart[prev+1];j++){
                int id=e.pairTo[j];
                if(e.freq(id,ime.mode)>0&&!ime.rules.skip("",e.word[id]))top.add(id,context.prior(id,ime.mode));
            }
            for(int k=0;k<top.size;k++){
                String word=ime.format(e.word[top.ids[k]],ime.shift,text);
                ime.option(k,word,separator+word+" ",0,"");
            }
        }
        boolean any=!ime.captions[0].isEmpty();
        if(!any&&!english){emoji(text,2);return;}
        if(any&&ime.prefs.getBoolean("compose",false)){
            String phrase=Compose.suggest(ime,text);
            if(!phrase.isEmpty())ime.option(2,phrase,separator+phrase+" ",0,"");
        }
        emoji(text,ime.captions[2].indexOf(' ')>=0?1:2);
        predicting=any;ime.expected=Keyboard.tail(text);ime.board.invalidate();
        if(!usedNeural&&(v2!=null||english))refreshNeural(e,text,separator);
    }

    private void refreshNeural(Engine data,String text,String separator){
        String anchor=NextContext.anchor(text);
        if(anchor.isEmpty())return;
        final long ticket=++predictTicket;
        final int ver=ime.revision;
        final int langMode=ime.mode;
        final android.content.Context app=ime.getApplicationContext();
        final NextContext.State prior=ime.nextContextSnapshot();
        Config.worker.execute(()->{
            if(ticket!=predictTicket||Config.data!=data)return;
            // Prefer Flagship SvaleLM (Gemma-3-270M, 32.6% top-3 on English + Danish support!)
            V2Engine v2=Config.v2(app,data);
            if(v2!=null){
                V2Engine.HeadSnapshot snap=v2.prepare(text,langMode);
                if(ticket!=predictTicket||snap==null||!snap.ready)return;
                int[] ids=langMode==1?snap.topEn:langMode==2?snap.topDa:snap.topBoth;
                if(ids==null||ids.length==0||ticket!=predictTicket)return;
                Config.ui.post(()->{
                    if(ticket!=predictTicket||ver!=ime.revision||!eligible()||Config.data!=data||
                            ime.mode!=langMode||ime.phraseUndo||ime.board==null||ime.board.down!=null||ime.board.page!=0)return;
                    String b=ime.before();
                    if(!b.equals(text)||!ime.valid(b)||!ime.atEnd(b))return;
                    if(!predicting&&(!ime.captions[0].isEmpty()||!ime.captions[1].isEmpty()))return;
                    applyNeural(data,text,separator,ids);
                });
                return;
            }
            if(langMode!=1)return;
            Meaning ctx=Config.contextualModel(app);
            if(ctx==null||ticket!=predictTicket)return;
            NextContext.Pool pool=Config.nextPool(data,ctx);
            NextContext.State state=NextContext.upgrade(prior,text,Config.meaning(app),Config.companion(app),ctx);
            if(state==null||state.hc8==null||ticket!=predictTicket)return;
            int[] ids=NextContext.predict(data,text,state,pool,6);
            if(ids==null||ids.length==0||ticket!=predictTicket)return;
            Config.ui.post(()->{
                if(ticket!=predictTicket||ver!=ime.revision||!eligible()||Config.data!=data||
                        ime.mode!=1||ime.phraseUndo||ime.board==null||ime.board.down!=null||ime.board.page!=0)return;
                String b=ime.before();
                if(!b.equals(text)||!ime.valid(b)||!ime.atEnd(b))return;
                if(!predicting&&(!ime.captions[0].isEmpty()||!ime.captions[1].isEmpty()))return;
                ime.publishNextContext(state);
                applyNeural(data,text,separator,ids);
            });
        });
    }

    private void applyNeural(Engine data,String text,String separator,int[] ids){
        int[] open=new int[3];
        int count=0;
        for(int s=0;s<3;s++){
            if(slotBusy(s)||ime.captions[s].indexOf(' ')>=0)continue;
            open[count++]=s;
        }
        if(count==0)return;
        int placed=0;
        for(int id:ids){
            if(placed>=count)break;
            String raw=data.word[id];
            if(ime.rules.skip("",raw))continue;
            String word=ime.format(raw,ime.shift,text);
            boolean dup=false;
            for(int p=0;p<placed;p++)if(ime.captions[open[p]].equalsIgnoreCase(word)){dup=true;break;}
            if(dup)continue;
            ime.option(open[placed++],word,separator+word+" ",0,"");
        }
        if(placed>0){
            for(int p=placed;p<count;p++)ime.option(open[p],"","",0,"");
            predicting=true;
            ime.board.invalidate();
        }
    }
}
