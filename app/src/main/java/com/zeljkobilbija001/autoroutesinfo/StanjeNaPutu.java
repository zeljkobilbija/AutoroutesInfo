package com.zeljkobilbija001.autoroutesinfo;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stanje na putu za jednu autoroute: događaji Bison Futé-a (DGITM, DATEX II) uz potpisane licence
 * „Action C“ (bezbednost na putu – prikazuje se pre ostalih) i „Action B“ (sav saobraćaj na državnoj
 * mreži, i autoputevi sa naplatom: Vinci, APRR, Sanef…). Login je samo na našem posredniku
 * (evis-posrednik /fr), koji fajlove prosleđuje neizmenjene. C ~0,9 MB, B ~4,4 MB, ali stižu kao gzip
 * (~50 KB i ~230 KB); čuvaju se 60 s, a nepromenjen fajl se ne preuzima ponovo (If-Modified-Since → 304).
 */
public final class StanjeNaPutu {

    public interface Odgovor {
        /** Poziva se na glavnoj niti; null ako podaci nisu stigli. */
        void stiglo(List<Dogadjaj> dogadjaji);
    }

    private static final String POSREDNIK = "https://evis-posrednik.zeljkobilbija.workers.dev/fr?tok=";
    private static final long KES_MS = 60_000L;
    private static final ExecutorService NIT = Executors.newSingleThreadExecutor();
    private static final Pattern SITUACIJA = Pattern.compile(
            "<ns2:situation id=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</ns2:situation>");

    /** Jedan tok (C ili B) sa svojim kešom. */
    private static final class Tok {
        final String ime;
        String tekst, izmenjen;
        long vreme;

        Tok(String ime) {
            this.ime = ime;
        }
    }

    private static final Tok TOK_C = new Tok("c"), TOK_B = new Tok("b");

    private StanjeNaPutu() { }

    public static void ucitaj(Context c, String autoput, Odgovor odgovor) {
        Handler glavna = new Handler(Looper.getMainLooper());
        NIT.execute(() -> {
            List<Dogadjaj> l;
            try {
                l = preuzmi(c, autoput);
            } catch (Exception e) {
                l = null;
            }
            List<Dogadjaj> konacno = l;
            glavna.post(() -> odgovor.stiglo(konacno));
        });
    }

    /**
     * Preuzimanje na tekućoj niti (i za proveru u pozadini). Poruke „Action C“ (bezbednost) uvek idu
     * prve (licenca); unutar grupe najnovija prva bez obzira na važnost (važnost pokazuje boja), poruke
     * bez vremena na kraj; isto vreme: važnija prva. Ako stigne samo jedan tok, prikazuje se on.
     */
    public static List<Dogadjaj> preuzmi(Context c, String autoput) throws Exception {
        String xmlC = null, xmlB = null;
        Exception greska = null;
        try {
            xmlC = podaci(TOK_C);
        } catch (Exception e) {
            greska = e;
        }
        try {
            xmlB = podaci(TOK_B);
        } catch (Exception e) {
            greska = e;
        }
        if (xmlC == null && xmlB == null) throw greska;
        long sad = System.currentTimeMillis();
        Autoput ap = Autoputevi.poId(autoput);
        Podaci p = ap == null ? null : Podaci.za(c, ap);
        String put = autoput.toUpperCase(java.util.Locale.ROOT);
        List<Dogadjaj> l = new ArrayList<>();
        java.util.Set<String> vidjeni = new java.util.HashSet<>();
        dodaj(l, vidjeni, xmlC, true, put, p, sad);
        dodaj(l, vidjeni, xmlB, false, put, p, sad);
        Collections.sort(l, (a, b) -> a.bezbednost != b.bezbednost ? (a.bezbednost ? -1 : 1)
                : a.pocetak != b.pocetak ? Long.compare(b.pocetak, a.pocetak)
                : Integer.compare(a.vrsta, b.vrsta));
        return l;
    }

    private static void dodaj(List<Dogadjaj> l, java.util.Set<String> vidjeni, String xml, boolean bezbednost,
                              String put, Podaci p, long sad) {
        if (xml == null) return;
        Matcher m = SITUACIJA.matcher(xml);
        while (m.find()) {
            String sit = m.group(2);
            if (vidjeni.contains(m.group(1)) || !Dogadjaj.putevi(sit).contains(put)) continue;
            Dogadjaj d = Dogadjaj.izDatex(m.group(1), sit, sad, bezbednost);
            if (d == null) continue;
            vidjeni.add(m.group(1));
            l.add(d.saSmerom(p));
        }
    }

    private static String podaci(Tok tok) throws Exception {
        synchronized (tok) {
            long sad = System.currentTimeMillis();
            if (tok.tekst != null && sad - tok.vreme < KES_MS) return tok.tekst;
            HttpURLConnection v = (HttpURLConnection) new URL(POSREDNIK + tok.ime).openConnection();
            v.setConnectTimeout(10000);
            v.setReadTimeout(30000);
            v.setRequestProperty("User-Agent", "AutoroutesInfo-Android");
            v.setRequestProperty("Accept", "application/xml, text/xml");
            // gzip: HttpURLConnection ga sam traži i raspakuje (ne postavljati Accept-Encoding ručno)
            if (tok.tekst != null && tok.izmenjen != null) v.setRequestProperty("If-Modified-Since", tok.izmenjen);
            try {
                int kod = v.getResponseCode();
                if (kod == 304 && tok.tekst != null) {
                    tok.vreme = sad;
                    return tok.tekst;
                }
                if (kod != 200) throw new Exception("HTTP " + kod);
                StringBuilder sb = new StringBuilder("b".equals(tok.ime) ? 4_600_000 : 1_000_000);
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(v.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[65536];
                    int n;
                    while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
                }
                tok.tekst = sb.toString();
                tok.izmenjen = v.getHeaderField("Last-Modified");
                tok.vreme = sad;
                return tok.tekst;
            } finally {
                v.disconnect();
            }
        }
    }
}
