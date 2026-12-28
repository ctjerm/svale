package dk.svale.ime;

import java.io.*;
import java.nio.file.*;
import java.security.*;

/** Only the two reproducible OPUS-MT exports are accepted, independent of the file name. */
enum TranslationPack {
    EN_DA("en-da","English → Danish","9742cf85b79b2848020c2b673c7e01bbf06bc16477c9201cd31a059a3a089c9d"),
    DA_EN("da-en","Danish → English","9105c9b676aa17b848d6fc81f5d141dbb38497f5b94b4f110364d1f14415b4b0");

    static final int SIZE=76462550;
    final String pair,label;
    private final String hash;
    TranslationPack(String pair,String label,String hash){this.pair=pair;this.label=label;this.hash=hash;}
    File file(File dir){return new File(dir,"Svale-"+pair+".svmt");}
    boolean installed(File dir){return file(dir).length()==SIZE;}
    TranslationPack other(){return this==EN_DA?DA_EN:EN_DA;}

    static TranslationPack install(File dir,InputStream input)throws IOException{
        if(input==null)throw new IOException("Missing pack");
        MessageDigest sha;
        try{sha=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
        File partial=File.createTempFile("translation-",".part",dir);
        try{
            int total=0;
            try(FileOutputStream stream=new FileOutputStream(partial)){
                byte[] buffer=new byte[65536];
                int n;
                while((n=input.read(buffer))!=-1){
                    total+=n;
                    if(n==0||total>SIZE)throw new IOException("Unexpected pack size");
                    sha.update(buffer,0,n);stream.write(buffer,0,n);
                }
                if(total!=SIZE)throw new IOException("Incomplete translation pack");
                stream.getFD().sync();
            }
            StringBuilder digest=new StringBuilder();
            for(byte b:sha.digest())digest.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
            for(TranslationPack pack:values())if(pack.hash.contentEquals(digest)){
                Files.move(partial.toPath(),pack.file(dir).toPath(),StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
                return pack;
            }
            throw new IOException("Unknown translation pack");
        }finally{Files.deleteIfExists(partial.toPath());}
    }
}
