package dk.svale.ime;

public final class PhraseScoreChecks {
    static PhraseScore check(String expected,String observed,int matched,int omitted,int extra,int wrong){
        PhraseScore s=PhraseScore.compare(expected.split(" "),observed);
        if(s.matched!=matched||s.missed!=omitted||s.extra!=extra||s.wrong!=wrong||
           s.words!=matched+omitted+wrong||s.phrases!=1||s.perfect!=(omitted+extra+wrong==0?1:0))
            throw new AssertionError(expected+" / "+observed+"\n"+s.summary());
        return s;
    }

    public static void main(String[] args){
        PhraseScore total=new PhraseScore();
        total.include(check("let me know","let know",2,1,0,0));
        total.include(check("i know","i i know",2,0,1,0));
        total.include(check("on time","in time",1,0,0,1));
        total.include(check("i","i ",1,0,0,0));
        if(total.words!=8||total.matched!=6||total.missed!=1||total.extra!=1||total.wrong!=1||
           total.phrases!=4||total.perfect!=1||!total.summary().contains("37.50% word error rate"))
            throw new AssertionError(total.summary());
        check("we can go","",0,3,0,0);
        check("we can go","can go",2,1,0,0);
        check("you can go","you can",2,1,0,0);
        check("yes yes please","yes please",2,1,0,0);
        check("go now","now go",1,1,1,0);
        check("we'll go","well go",1,0,0,1);
        check("i","?",0,0,0,1);
        check("a","a b c d",1,0,3,0);
        System.out.println("PASS phrase alignment with omitted, inserted, replaced and repeated words");
    }
}
