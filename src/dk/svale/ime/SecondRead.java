package dk.svale.ime;
import java.io.*;
import java.util.*;
import static java.lang.Math.*;
/** Single-tap earlier word suggestions. All fields are detached from the editor on the UI thread. */
final class SecondRead {
    static final float MARGIN=.4f,RELATIVE=-5f;
    private static final int[] COMMON={
        1996,1997,1998,1999,2003,2000,2001,2002,2009,2005,2004,2024,2011,2010,2036,2023,
        2007,2006,2012,2038,2020,2013,2008,2019,2022,2027,2031,2049,2016,2025,2028,2048,
        2045,2042,2037,2030,2044,2060,2034,2122,2018,2116,2047,2070,2014,2035,2109,2064,
        2021,2087,2076,2069,2046,2119,2101,2195,2093,2059,2062,2082,2053,2124,2284,2150,
        2141,2315,2029,2170,2112,2089,2171,2237,2043,2052,2103,2090,2411,2085,2039,2169,
        2152,2058,2081,2040,2209,2084,2107,2421,2145,2051,2032,2176,2083,2104,2167,2055,
        2168,2096,2366,2221,2117,2224,2041,2118,2200,2073,2189,2334,2181,2201,2077,2120,
        2274,2193,2306,2206,2364,2097,2108,2143,2179,2443,2148,2188,2314,2110,2106,2068,
        2372,2086,2367,2151,2312,2137,2066,2536,2266,2747,2147,3002,2178,2641,2235,2241,
        2434,2142,2065,2276,2220,2379,2144,2350,2270,2194,2299,2261,2196,2496,2172,2197,
        2162,2155,2088,2165,2219,2186,2071,2950,2506,2111,2114,2352,2164,2187,2198,2225,
        2316,2105,2280,2416,2180,2130,2426,2338,2714,2264,2211,2247,2351,2146,2307,2328,
        2380,2363,2208,2267,2218,2136,3230,2296,2173,2017,2216,2253,2079,2430,2574,2788,
        2160,3950,2823,2207,2125,2092,2329,2517,2573,2300,2067,2275,2166,2236,2191,2433,
        2210,2761,2074,2499,2057,2291,2374,3227,2095,2054,2759,2349,2231,2240,2550,2212,
        2776,2365,2691,2394,2304,2451,2156,2649,2277,2444,2279,2203,2838,2476,2214,2320,
        2311,2177,2248,2427,2445,2588,2464,2626,2697,2061,2569,2590,2302,2333,2774,2468,
        2764,2405,2138,2326,2513,2783,2596,2317,2283,2576,3464,2442,2265,2413,2377,2252,
        3518,2234,2345,2479,2802,2458,2815,2269,2493,2190,2835,2800,2816,3273,2259,2529,
        2402,2309,3262,3297,2609,2478,2318,2551,2640,2744,2202,2942,2516,2515,2862,2642,
        2965,3078,2582,2331,2381,2126,3615,2473,3525,2353,2520,2408,3065,2127,2922,2217,
        2653,2204,2373,2981,2773,2580,2678,2419,2670,3774,2548,2391,2471,2439,2335,3365,
        2864,2530,2510,2625,2535,2332,2750,2508,2343,2091,2728,2737,2491,2557,2578,2323,
        2344,2396,2587,2132,2375,4141,2564,2346,2250,2715,3481,3397,2789,2973,2348,2056
    };
    // Copy only the words and bounded candidate evidence on the editor thread.
    // The background worker never inspects an InputConnection or mutable state.
    static final class ReviewInput {
        final String[] words;
        final int[] offsets;
        final String[][] names;
        final float[][] gaps;
        int options;
        ReviewInput(String[] w){
            words=w;int n=w.length;offsets=new int[n];names=new String[n][10];gaps=new float[n][10];
        }
        static ReviewInput prepare(Phrases m,String line,int mode,Map<Integer,Engine.Picks> traces){
            if(mode!=1||line.length()>108||traces==null||!line.contains(" "))return null;
            String[] words=line.toLowerCase(Locale.ROOT).split(" ",-1);
            if(words.length>16)return null;
            ReviewInput r=new ReviewInput(words);
            int start=0;
            Engine e=m.e;
            for(int i=0;i<words.length;i++){
                String old=words[i];
                if(old.isEmpty())return null;
                Engine.Picks z=traces.get(start);
                if(z==null||z.size==0||z.path==null||!old.equals(e.word[z.ids[0]]))return null;
                r.offsets[i]=start;
                if(i>=words.length-4&&i<words.length-1&&old.length()>=2&&z.geometry!=null&&
                        !m.reserved(old)&&!Review.protectedMeaning(old)&&!e.personalPaths.containsKey("e."+old)&&
                        (line.startsWith(old,start)||start==0&&line.startsWith(Character.toUpperCase(old.charAt(0))+old.substring(1)))){
                    for(int j=1;j<min(10,z.size);j++){
                        float gap=z.scores[j]-z.scores[0];
                        if(gap< -4.2f)break;
                        String w=e.word[z.ids[j]];
                        if(z.geometry[j]-z.geometry[0]< -4.2f||w.length()<2||Review.protectedMeaning(w)||m.reserved(w)||e.personalPaths.containsKey("e."+w))continue;
                        r.names[i][j]=w;r.gaps[i][j]=gap;r.options++;
                    }
                }
                start+=old.length()+1;
            }
            return r.options==0?null:r;
        }
    }
    static final class Choice {
        int position;String word;float margin,relative;
    }
    static List<Choice> rank(Meaning lm,ReviewInput r){
        List<Choice> pool=new ArrayList<>(3);
        if(r==null||lm==null)return pool;
        for(int i=r.words.length-2;i>=max(0,r.words.length-4);i--){
            int origin=lm.id(r.words[i]);if(origin<0)continue;
            float[] state=null;
            float score=0,second=0,base=0;String word=null;
            for(int j=1;j<10;j++){
                String w=r.names[i][j];if(w==null)continue;
                int t=lm.id(w);if(t<0)continue;
                if(state==null){
                    state=lm.masked(r.words,i);if(state==null)return Collections.emptyList();
                    base=lm.logit(state,origin);
                }
                float gain=r.gaps[i][j]+Meaning.GAIN*max(-10f,min(10f,lm.logit(state,t)-base));
                if(gain>score){second=score;score=gain;word=w;}
                else second=max(second,gain);
            }
            if(word!=null){
                float best=Float.NEGATIVE_INFINITY;
                for(int token:COMMON)best=max(best,lm.logit(state,token));
                Choice c=new Choice();c.word=word;c.position=i;c.margin=score-second;
                c.relative=lm.logit(state,lm.id(word))-best;
                pool.add(c);
            }
        }
        return pool;
    }
    static Choice select(List<Choice> pool,ReviewInput input,Set<Integer> shown,float minMargin,float minRelative){
        Choice answer=null;
        for(Choice c:pool){
            if(c.margin<minMargin||c.relative<minRelative||shown.contains(input.offsets[c.position]))continue;
            if(answer==null||c.margin>answer.margin)answer=c;
        }
        return answer;
    }
}
