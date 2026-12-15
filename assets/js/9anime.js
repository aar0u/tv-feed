// 9anime (9anime.blue), FongMi new JS API. Browsing parses the site's HTML; playback resolves the MegaPlay embed
// without a browser: embed page data-id -> /stream/getSources -> AES-CBC "enc" -> HLS master playlist.
import {Spider} from "catvod";
import {load} from "assets://js/vendor/cheerio.min.js";
import "assets://js/vendor/crypto-js.js";

const CryptoJS = globalThis.CryptoJS;
const DOMAIN = "https://9anime.blue";
const UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";
// From megaplay.buzz/lib/app.main.js (DOMAINS_ENC_KEY/IV); the same key decrypts getSources. If playback breaks, re-read that file.
const MEGAPLAY_KEY = "i?LMTAx0Q6,:}50U";
const MEGAPLAY_IV = "W0;27ToaUpl_P%'c";
// Only these embeds resolve without a browser (vidwish getSources is 404; megaplay ani/mal and zokoanime have no data-id).
const PLAYABLE = /^https:\/\/megaplay\.buzz\/stream\/s-2\//;

export default class NineAnime extends Spider {
    async html(url, headers = {}) {
        const res = await this.net.req(url, {headers: {"User-Agent": UA, ...headers}, timeout: 15000});
        if (res.error || res.code >= 400) throw new Error(`${url}: ${res.error || "HTTP " + res.code}`);
        return res.content;
    }

    async homeContent(filter) {
        const $ = load(await this.html(DOMAIN + "/home"));
        const seen = new Set();
        const list = [...topList($), ...cards($)].filter((v) => !seen.has(v.vod_id) && seen.add(v.vod_id));
        // the site's only browse filter is its genre pages (/genre/<slug>/); there is no language or year filter
        const genres = [];
        $("a[href^='/genre/']").each((_, el) => {
            const v = ($(el).attr("href").match(/^\/genre\/([^/?]+)/) || [])[1], n = $(el).text().trim();
            if (v && n && !genres.some((g) => g.v === v)) genres.push({n, v});
        });
        const filters = genres.length ? {"/home": [{key: "genre", name: "类型", value: [{n: "全部", v: ""}, ...genres]}]} : {};
        return {class: [{type_id: "/home", type_name: "首页"}], filters, list};
    }

    async categoryContent(tid, pg, filter, extend) {
        const genre = extend?.genre;
        if (!genre) {
            const list = cards(load(await this.html(DOMAIN + tid)));
            return {list, page: 1, pagecount: 1, limit: list.length, total: list.length};
        }
        const page = Math.max(1, Number(pg) || 1);
        const html = await this.html(`${DOMAIN}/genre/${encodeURIComponent(genre)}${page > 1 ? "?page=" + page : "/"}`);
        const list = cards(load(html));
        const last = Math.max(page, ...[...html.matchAll(/\?page=(\d+)/g)].map((m) => Number(m[1])));
        return {list, page, pagecount: last, limit: list.length, total: last * list.length};
    }

    async searchContent(key, quick, pg = "1") {
        return {list: cards(load(await this.html(DOMAIN + "/search?q=" + encodeURIComponent(key))))};
    }

    async detailContent(ids) {
        const id = detailId(ids[0]);
        const html = await this.html(DOMAIN + id);
        const $ = load(html);
        const episodes = [], seen = new Set();
        $(".episode-card").each((_, el) => {
            const url = $(el).attr("href");
            if (!url || !url.includes("/episode-") || seen.has(url)) return;
            seen.add(url);
            episodes.push(`${$(el).find(".ep-num").text().trim().replace(/^EP\s*/i, "") || url.match(/episode-(\d+)/)?.[1]}$${url}`);
        });
        // the page renders only some episode cards; the rest follow the slug pattern
        const total = Number((html.match(/var\s+totalEpisodes\s*=\s*(\d+)/) || [])[1]);
        const slug = (html.match(/var\s+animeSlug\s*=\s*['"]([^'"]+)['"]/) || [])[1];
        if (slug && total > episodes.length) {
            for (let i = 1; i <= total; i++) if (!seen.has(`/anime/${slug}/episode-${i}/`)) episodes.push(`${i}$/anime/${slug}/episode-${i}/`);
        }
        const servers = episodes.length ? await this.servers(episodes[0].split("$")[1]) : [];
        const flags = servers.map((s) => s.flag);
        const genres = $(".genres a, .genre-tag").map((_, el) => $(el).text().trim()).get().filter(Boolean);
        return {list: [{
            vod_id: id,
            vod_name: $(".anime-title, h1").first().text().trim(),
            vod_pic: $(".poster-col img, img.poster-img, .anime-poster img").first().attr("src"),
            type_name: $(".meta-row .meta-badge").filter((_, el) => /^(TV|Movie)$/.test($(el).text().trim())).first().text().trim(),
            vod_year: $(".stat-item:contains('Year') .stat-value").first().text().trim(),
            vod_area: genres.join(","),
            vod_remarks: info($, "Status:"),
            vod_director: info($, "Studio:"),
            vod_content: $(".description").first().text().trim(),
            vod_play_from: flags.join("$$$"),
            vod_play_url: flags.map(() => episodes.join("#")).join("$$$")
        }]};
    }

    // Playable servers of an episode as {flag: "dub-MegaPlay", url}; dub first, as the site lists them.
    async servers(episode) {
        const html = await this.html(DOMAIN + episode);
        return ["dub", "sub"].flatMap((type) => serverList(html, type + "Servers")
            .filter((s) => PLAYABLE.test(s.url))
            .map((s) => ({flag: `${type}-${s.name}`, url: s.url})));
    }

    async playerContent(flag, id) {
        const server = (await this.servers(id)).find((s) => s.flag === flag);
        if (!server) throw new Error(`no playable server ${flag} for ${id}`);
        const origin = new URL(server.url).origin;
        const dataId = ((await this.html(server.url, {Referer: DOMAIN + "/"})).match(/data-id="(\d+)"/) || [])[1];
        if (!dataId) throw new Error("embed page has no data-id: " + server.url);
        const res = await this.net.req(`${origin}/stream/getSources?id=${dataId}`,
            {headers: {"User-Agent": UA, Referer: server.url, "X-Requested-With": "XMLHttpRequest"}, timeout: 15000});
        if (res.error || res.code >= 400) throw new Error("getSources: " + (res.error || "HTTP " + res.code));
        const data = JSON.parse(res.content);
        const file = data.enc ? JSON.parse(decrypt(data.enc)).file : data.sources?.file;
        if (!file) throw new Error("getSources returned no file");
        const subs = (data.tracks || []).filter((t) => t.kind === "captions" && t.file)
            .map((t) => ({url: t.file, name: t.label || "Subtitle", lang: t.label || "", format: "text/vtt"}));
        // the CDN answers 403 without the embed's origin as Referer
        return {parse: 0, url: file, header: {"User-Agent": UA, Referer: origin + "/"}, subs};
    }
}

// AES-256-CBC with the key and IV zero-padded to 32 and 16 bytes, as the player's padKeyBytes does; enc is base64url.
function decrypt(enc) {
    const bytes = (text, n) => {
        const hex = CryptoJS.enc.Utf8.parse(text).toString(CryptoJS.enc.Hex).slice(0, n * 2);
        return CryptoJS.enc.Hex.parse(hex.padEnd(n * 2, "0"));
    };
    const cipher = CryptoJS.enc.Base64.parse(enc.replace(/-/g, "+").replace(/_/g, "/"));
    return CryptoJS.AES.decrypt({ciphertext: cipher}, bytes(MEGAPLAY_KEY, 32),
        {iv: bytes(MEGAPLAY_IV, 16), mode: CryptoJS.mode.CBC, padding: CryptoJS.pad.Pkcs7}).toString(CryptoJS.enc.Utf8);
}

function serverList(html, key) {
    const matched = html.match(new RegExp(`${key}\\s*:\\s*(\\[[\\s\\S]*?\\])`));
    try { return matched ? JSON.parse(matched[1]) : []; } catch { return []; }
}

function detailId(id) {
    const matched = id?.match(/^(\/anime\/[^/]+\/)(?:episode-\d+\/)?$/);
    return matched ? matched[1] : id;
}

function info($, label) {
    return $(".info-grid div").filter((_, el) => $(el).find(".label").text().trim() === label).first().find(".value").text().trim();
}

function topList($) {
    return $(".top-h1, .top-row").map((_, el) => {
        const $el = $(el);
        const rank = $el.find(".top-rank, .top-rk").first().text().trim();
        const views = $el.find(".top-h1-v, .top-rv").first().text().replace(/\s+/g, " ").trim();
        return {
            vod_id: detailId($el.attr("href")),
            vod_name: $el.find(".top-h1-n, .top-rn").first().text().trim(),
            vod_pic: $el.find("img").first().attr("src"),
            vod_remarks: [rank && "#" + rank, views].filter(Boolean).join(" ")
        };
    }).get().filter((v) => v.vod_id && v.vod_name);
}

function cards($) {
    return $(".flw-item, .a-card").map((_, el) => {
        const $el = $(el);
        const $link = $el.find(".film-detail .film-name a, > a").first();
        const $img = $el.find("img.film-poster-img, .a-poster img").first();
        return {
            vod_id: detailId($link.attr("href")),
            vod_name: $link.find(".a-name").text().trim() || $link.attr("title") || $link.text().trim(),
            vod_pic: $img.attr("data-src") || $img.attr("src"),
            vod_remarks: $el.find(".tick-item, .b-hd, .b-sub, .b-dub").map((_, x) => $(x).text().trim()).get().join(" ")
        };
    }).get().filter((v) => v.vod_id && v.vod_name);
}
