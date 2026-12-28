package dk.svale.media;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** HTTPS-only client for KLIPY v2 (Tenor-compatible) and GIPHY v1 GIF & Sticker APIs. */
final class MediaApi {
    static final class Page {
        final List<MediaCache.Entry> items;
        final String nextPos;
        final String error;
        Page(List<MediaCache.Entry> items,String nextPos,String error){
            this.items=items;this.nextPos=nextPos==null?"":nextPos;this.error=error==null?"":error;
        }
    }

    static Page fetch(Context c,String kind,String query,String pos,String lang){
        String provider=MediaConfig.provider(c);
        String key=MediaConfig.apiKey(c,provider);
        if(key.isEmpty())return new Page(Collections.emptyList(),"","Add your free "+MediaConfig.providerLabel(provider)+" API key in Svale Media.");
        return fetchWith(provider,key,MediaConfig.rating(c),kind,query,pos,lang);
    }

    static Page fetchWith(String provider,String key,String rating,String kind,String query,String pos,String lang){
        try{
            boolean sticker="sticker".equalsIgnoreCase(kind);
            String q=query==null?"":query.trim();
            if(MediaConfig.PROVIDER_GIPHY.equals(provider))return fetchGiphy(key,rating,sticker,q,pos,lang);
            return fetchKlipy(key,rating,sticker,q,pos,lang);
        }catch(Exception ex){
            String msg=ex.getMessage();
            return new Page(Collections.emptyList(),"",msg==null||msg.isEmpty()?"Network error":msg);
        }
    }

    private static String getJson(String urlStr)throws IOException{
        HttpURLConnection conn=(HttpURLConnection)new URL(urlStr).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Accept","application/json");
        conn.setRequestProperty("User-Agent","SvaleMedia/1.0");
        try{
            int code=conn.getResponseCode();
            InputStream stream=code>=200&&code<300?conn.getInputStream():conn.getErrorStream();
            String body=readAll(stream);
            if(code==401||code==403)throw new IOException("Invalid API key (HTTP "+code+")");
            if(code==429)throw new IOException("Rate limit reached (HTTP 429)");
            if(code<200||code>=300)throw new IOException("Provider error (HTTP "+code+")");
            return body;
        }finally{conn.disconnect();}
    }

    private static String readAll(InputStream in)throws IOException{
        if(in==null)return "";
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] buf=new byte[8192];int n;
        while((n=in.read(buf))!=-1){
            out.write(buf,0,n);
            if(out.size()>2*1024*1024)break;
        }
        return new String(out.toByteArray(),StandardCharsets.UTF_8);
    }

    private static String enc(String s)throws IOException{
        return URLEncoder.encode(s,"UTF-8");
    }

    private static Page fetchKlipy(String key,String rating,boolean sticker,String q,String pos,String lang)throws Exception{
        String filter="g".equals(rating)?"high":"pg-13".equals(rating)?"low":"medium";
        String locale="da".equalsIgnoreCase(lang)?"da_DK":"en_US";
        String endpoint=q.isEmpty()?"featured":"search";
        StringBuilder url=new StringBuilder("https://api.klipy.com/v2/").append(endpoint)
            .append("?key=").append(enc(key))
            .append("&limit=24&locale=").append(locale)
            .append("&contentfilter=").append(filter);
        if(!q.isEmpty())url.append("&q=").append(enc(q));
        if(sticker){
            url.append("&searchfilter=sticker&media_filter=webp_transparent,tinywebp_transparent,tinygif_transparent,gif_transparent,webp,tinygif,gif");
        }else{
            url.append("&media_filter=tinygif,gif,webp");
        }
        if(pos!=null&&!pos.isEmpty())url.append("&pos=").append(enc(pos));

        JSONObject root=new JSONObject(getJson(url.toString()));
        JSONArray arr=root.optJSONArray("results");
        String next=root.optString("next","");
        if(arr==null&&root.has("data")){
            JSONObject data=root.optJSONObject("data");
            if(data!=null){
                arr=data.optJSONArray("data");
                if(next.isEmpty())next=data.optString("cursor","");
            }
        }
        List<MediaCache.Entry> items=new ArrayList<>();
        if(arr!=null){
            for(int i=0;i<arr.length();i++){
                JSONObject obj=arr.optJSONObject(i);
                if(obj==null)continue;
                String id="k_"+obj.optString("id",String.valueOf(i));
                String title=obj.optString("title",obj.optString("content_description",q.isEmpty()?"GIF":q));
                JSONObject fmts=obj.optJSONObject("media_formats");
                String thumb="",media="",mime=sticker?"image/webp":"image/gif";
                int w=200,h=200;
                if(fmts!=null){
                    String[] thumbKeys=sticker
                        ?new String[]{"tinywebp_transparent","tinygif_transparent","webp_transparent","tinygif","webp","gif"}
                        :new String[]{"tinygif","webp","gif"};
                    String[] mediaKeys=sticker
                        ?new String[]{"webp_transparent","gif_transparent","webp","gif","tinywebp_transparent","tinygif"}
                        :new String[]{"gif","webp","tinygif"};
                    JSONObject tObj=firstObj(fmts,thumbKeys);
                    JSONObject mObj=firstObj(fmts,mediaKeys);
                    if(tObj!=null){
                        thumb=tObj.optString("url","");
                        JSONArray dims=tObj.optJSONArray("dims");
                        if(dims!=null&&dims.length()>=2){w=dims.optInt(0,200);h=dims.optInt(1,200);}
                    }
                    if(mObj!=null){
                        media=mObj.optString("url","");
                        if(media.toLowerCase(Locale.ROOT).contains(".webp"))mime="image/webp";
                        else if(media.toLowerCase(Locale.ROOT).contains(".png"))mime="image/png";
                        else mime="image/gif";
                    }
                }else if(obj.has("file")){
                    JSONObject f=obj.optJSONObject("file");
                    if(f!=null){
                        thumb=f.optString("webp",f.optString("gif",""));
                        media=f.optString(sticker?"webp":"gif",thumb);
                        mime=media.endsWith(".webp")?"image/webp":"image/gif";
                    }
                }
                if(thumb.isEmpty())thumb=media;
                if(media.isEmpty())media=thumb;
                if(!thumb.startsWith("https://"))continue;
                MediaCache.Entry entry=new MediaCache.Entry(id,title,mime,thumb,media,Math.max(40,w),Math.max(40,h));
                MediaCache.remember(entry);
                items.add(entry);
            }
        }
        return new Page(items,next,"");
    }

    private static JSONObject firstObj(JSONObject parent,String[] keys){
        for(String k:keys){
            JSONObject o=parent.optJSONObject(k);
            if(o!=null&&o.optString("url","").startsWith("https://"))return o;
        }
        return null;
    }

    private static Page fetchGiphy(String key,String rating,boolean sticker,String q,String pos,String lang)throws Exception{
        int offset=0;
        if(pos!=null&&!pos.isEmpty())try{offset=Math.max(0,Integer.parseInt(pos));}catch(NumberFormatException ignored){}
        String type=sticker?"stickers":"gifs";
        String endpoint=q.isEmpty()?"trending":"search";
        StringBuilder url=new StringBuilder("https://api.giphy.com/v1/").append(type).append("/").append(endpoint)
            .append("?api_key=").append(enc(key))
            .append("&limit=24&offset=").append(offset)
            .append("&rating=").append(enc(rating));
        if(!q.isEmpty())url.append("&q=").append(enc(q)).append("&lang=").append("da".equalsIgnoreCase(lang)?"da":"en");

        JSONObject root=new JSONObject(getJson(url.toString()));
        JSONArray arr=root.optJSONArray("data");
        List<MediaCache.Entry> items=new ArrayList<>();
        if(arr!=null){
            for(int i=0;i<arr.length();i++){
                JSONObject obj=arr.optJSONObject(i);
                if(obj==null)continue;
                String id="g_"+obj.optString("id",String.valueOf(i));
                String title=obj.optString("title",q.isEmpty()?"GIF":q);
                JSONObject images=obj.optJSONObject("images");
                if(images==null)continue;
                JSONObject fwSmall=images.optJSONObject("fixed_width_small");
                JSONObject fw=images.optJSONObject("fixed_width");
                JSONObject down=images.optJSONObject("downsized");
                JSONObject orig=images.optJSONObject("original");
                JSONObject tObj=fwSmall!=null?fwSmall:fw;
                JSONObject mObj=sticker?(fw!=null?fw:orig):(down!=null?down:fw!=null?fw:orig);
                String thumb=pickGiphyUrl(tObj,true);
                String media=pickGiphyUrl(mObj,sticker);
                if(thumb.isEmpty())thumb=media;
                if(media.isEmpty())media=thumb;
                if(!thumb.startsWith("https://"))continue;
                int w=tObj!=null?tObj.optInt("width",200):200;
                int h=tObj!=null?tObj.optInt("height",200):200;
                String mime=media.toLowerCase(Locale.ROOT).contains(".webp")?"image/webp":"image/gif";
                MediaCache.Entry entry=new MediaCache.Entry(id,title,mime,thumb,media,Math.max(40,w),Math.max(40,h));
                MediaCache.remember(entry);
                items.add(entry);
            }
        }
        String next=items.size()>=24?String.valueOf(offset+items.size()):"";
        return new Page(items,next,"");
    }

    private static String pickGiphyUrl(JSONObject obj,boolean preferWebp){
        if(obj==null)return "";
        if(preferWebp){
            String webp=obj.optString("webp","");
            if(webp.startsWith("https://"))return webp;
        }
        String url=obj.optString("url","");
        if(url.startsWith("https://"))return url;
        String webp=obj.optString("webp","");
        return webp.startsWith("https://")?webp:"";
    }
}
