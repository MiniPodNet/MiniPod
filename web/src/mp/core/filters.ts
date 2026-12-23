// Topics, language and time. A topic matches a clip's hashtags; words in the text only stand in for
// clips without any. Mirrors iOS MPFeedFilters.
import type { Clip } from './posts'
import { load, save } from './storage'

export type Range = 'any' | 'day' | 'week'
export const RANGES: { id: Range; label: string; short: string; seconds: number }[] = [
  { id: 'any', label: 'Any time', short: 'Any time', seconds: 0 },
  { id: 'day', label: 'Last 24 hours', short: '24 hours', seconds: 86400 },
  { id: 'week', label: 'Last 7 days', short: '7 days', seconds: 7 * 86400 },
]
export type Sort = 'newest' | 'oldest' | 'liked'
export const SORTS: { id: Sort; label: string }[] = [
  { id: 'newest', label: 'Newest' }, { id: 'oldest', label: 'Oldest' }, { id: 'liked', label: 'Most liked' },
]

export interface Filters { topics: string[]; subs: Record<string, string[]>; languages: string[]; range: Range }
export const NO_FILTERS: Filters = { topics: [], subs: {}, languages: [], range: 'any' }

export const TOPICS: { name: string; subs: string[] }[] = [
  { name: 'News', subs: ['Local', 'World', 'Politics', 'Business'] },
  { name: 'Sports', subs: ['Football', 'Basketball', 'Running', 'Boxing'] },
  { name: 'Science', subs: ['Nature', 'Space', 'Health'] },
  { name: 'Tech', subs: ['AI', 'Phones', 'Bitcoin'] },
  { name: 'Culture', subs: ['Food', 'Travel', 'Books', 'History'] },
  { name: 'Faith', subs: ['Islam', 'Christianity'] },
  { name: 'Learning', subs: ['Languages', 'Explainers'] },
]

const KEYWORDS: Record<string, string[]> = {
  News: ['news', 'breaking', 'headlines', 'radio', 'crime', 'worldnews'],
  Local: ['local', 'community', 'city'],
  World: ['world', 'international', 'global'],
  Politics: ['politics', 'election', 'government', 'governance', 'democracy', 'parliament', 'policy', 'law'],
  Sports: ['sport', 'sports'],
  Football: ['football', 'soccer', 'premierleague'],
  Basketball: ['basketball', 'nba'],
  Running: ['running', 'marathon', 'run'],
  Boxing: ['boxing', 'ufc', 'mma'],
  Science: ['science', 'research', 'physics', 'chemistry', 'biology', 'geology', 'math', 'materials', 'engineering', 'electricity', 'metals', 'measurement'],
  Nature: ['nature', 'wildlife', 'climate', 'weather', 'ocean', 'water', 'volcanoes', 'agriculture', 'farming'],
  Space: ['space', 'nasa', 'astronomy'],
  Health: ['health', 'medicine', 'fitness', 'wellness'],
  Tech: ['tech', 'technology', 'software', 'computing', 'internet', 'networks', 'semiconductors', 'cryptography', 'nostr', 'security', 'gps', 'unicode'],
  AI: ['ai', 'llm', 'chatgpt', 'claude'],
  Phones: ['phone', 'phones', 'iphone', 'android'],
  Bitcoin: ['bitcoin', 'btc', 'lightning', 'sats'],
  Culture: ['culture', 'art', 'film', 'architecture', 'craft', 'chess'],
  Food: ['food', 'cooking', 'recipe', 'coffee', 'cheese'],
  Travel: ['travel', 'trip', 'aviation', 'passports', 'maps', 'navigation', 'rail', 'transport'],
  Books: ['books', 'book', 'reading'],
  Faith: ['faith', 'quran', 'bible', 'prayer', 'religion'],
  Islam: ['islam', 'quran', 'muslim', 'ramadan'],
  Christianity: ['christian', 'christianity', 'bible', 'church'],
  Business: ['business', 'economy', 'economics', 'markets', 'finance', 'trade', 'retail', 'shipping', 'logistics', 'manufacturing', 'pricing', 'property', 'smallbusiness', 'franchising', 'cashflow'],
  History: ['history', 'ancient', 'historical', 'archaeology'],
  Learning: ['learn', 'learning', 'education', 'explainer', 'productivity', 'careers', 'personaldevelopment', 'psychology', 'habits'],
  Languages: ['language', 'languages', 'linguistics', 'writing', 'arabic'],
  Explainers: ['explainer', 'explained'],
}

export const LANGUAGES: { code: string; name: string }[] = [
  { code: 'en', name: 'English' }, { code: 'ar', name: 'العربية' }, { code: 'es', name: 'Español' }, { code: 'zh', name: '中文' },
]
export const MORE_LANGUAGES: { code: string; name: string }[] = [
  { code: 'hi', name: 'हिन्दी' }, { code: 'fr', name: 'Français' }, { code: 'pt', name: 'Português' }, { code: 'ru', name: 'Русский' },
  { code: 'ur', name: 'اردو' }, { code: 'de', name: 'Deutsch' }, { code: 'ja', name: '日本語' }, { code: 'tr', name: 'Türkçe' },
  { code: 'sw', name: 'Kiswahili' },
]

// MARK: Hashtags

/** More looks like spam, and several relays drop such notes. */
export const MAX_HASHTAGS = 6

export const parseHashtags = (text: string): string[] => text.toLowerCase().split(/[^\p{L}\p{N}_-]+/u)
  .map(t => t.replace(/^[-_]+|[-_]+$/g, '')).filter(t => t && t.length <= 30)

export const hashtagsIn = (text: string): string[] => text.toLowerCase().split(/\s+/)
  .filter(w => w.startsWith('#') && w.length > 1).map(w => parseHashtags(w)[0]).filter(Boolean)

const hashtagsOf = (clip: Clip) => [...clip.tags.map(t => t.toLowerCase().replace(/^#+|#+$/g, '')), ...hashtagsIn(`${clip.title} ${clip.description}`)]

// MARK: News leaves the feeds after a week

export const NEWS_DAYS = 7
const NEWS = new Set(['news', 'breaking', 'breakingnews', 'worldnews', 'localnews', 'headlines'])
export const isNews = (tags: string[]) => tags.some(t => NEWS.has(t))
export const isOldNews = (clip: Clip) => clip.timestamp < Date.now() / 1000 - NEWS_DAYS * 86400 && isNews(hashtagsOf(clip))

// MARK: Language

const languageCache = new Map<string, string>()
const SCRIPTS: [RegExp, string][] = [
  [/[぀-ヿ]/, 'ja'], [/[一-鿿]/, 'zh'], [/[ऀ-ॿ]/, 'hi'], [/[Ѐ-ӿ]/, 'ru'],
  [/[ٹڈڑںےگچپ]/, 'ur'], [/[؀-ۿ]/, 'ar'],
]
const COMMON: Record<string, string[]> = {
  en: ['the', 'and', 'is', 'of', 'to', 'in', 'that', 'for', 'with', 'this', 'you', 'are', 'on', 'how', 'why', 'what', 'it', 'was'],
  es: ['el', 'la', 'los', 'las', 'que', 'de', 'y', 'en', 'un', 'una', 'por', 'con', 'para', 'es', 'del', 'como'],
  fr: ['le', 'la', 'les', 'des', 'est', 'et', 'une', 'un', 'pour', 'dans', 'que', 'qui', 'sur', 'avec', 'pas'],
  pt: ['o', 'os', 'as', 'que', 'de', 'do', 'da', 'em', 'um', 'uma', 'para', 'com', 'não', 'por', 'é'],
  de: ['der', 'die', 'das', 'und', 'ist', 'nicht', 'ein', 'eine', 'mit', 'für', 'auf', 'von', 'zu', 'den'],
  tr: ['ve', 'bir', 'bu', 'için', 'ile', 'de', 'da', 'çok', 'ne'],
  sw: ['na', 'ya', 'wa', 'kwa', 'ni', 'katika', 'hii', 'za', 'la'],
}

/** The language a clip declares (NIP-32), otherwise the one its text is clearly written in. */
export function languageOf(clip: Clip): string | null {
  const cached = languageCache.get(clip.id)
  if (cached !== undefined) return cached || null
  let result = clip.event.tags.find(t => t[0] === 'l' && t[1]?.length === 2)?.[1].toLowerCase() ?? ''
  const text = `${clip.title} ${clip.description}`.trim()
  if (!result && text.length >= 12) {
    result = SCRIPTS.find(([re]) => (text.match(new RegExp(re, 'g'))?.length ?? 0) >= 3)?.[1] ?? ''
    if (!result) {
      const words = text.toLowerCase().split(/[^\p{L}]+/u).filter(Boolean)
      const scores = Object.entries(COMMON).map(([code, list]) => ({ code, n: words.filter(w => list.includes(w)).length })).sort((a, b) => b.n - a.n)
      if (scores[0].n >= 2 && scores[0].n > scores[1].n) result = scores[0].code
    }
  }
  languageCache.set(clip.id, result)
  return result || null
}

const LANGUAGE_KEY = 'mp2.language'
const phoneLanguage = () => { const c = (navigator.language || 'en').split('-')[0].toLowerCase(); return c.length === 2 ? c : 'en' }
export const spokenLanguage = () => load<string>(LANGUAGE_KEY, '') || phoneLanguage()
export const setSpokenLanguage = (code: string) => save(LANGUAGE_KEY, code)
export function languageName(code: string): string {
  const known = [...LANGUAGES, ...MORE_LANGUAGES].find(l => l.code === code)
  if (known) return known.name
  try { return new Intl.DisplayNames([code], { type: 'language' }).of(code) ?? code.toUpperCase() } catch { return code.toUpperCase() }
}
export function spokenChoices() {
  const all = [...LANGUAGES, ...MORE_LANGUAGES]
  for (const code of [phoneLanguage(), spokenLanguage()]) if (!all.some(l => l.code === code)) all.push({ code, name: languageName(code) })
  return all
}

// MARK: Matching

const termsFor = (name: string) => [name.toLowerCase(), ...(KEYWORDS[name] ?? [])]
function wordsIn(clip: Clip): Set<string> {
  const tags = hashtagsOf(clip)
  if (tags.length) return new Set(tags)
  return new Set(`${clip.title} ${clip.description}`.toLowerCase().split(/[^\p{L}\p{N}-]+/u).filter(Boolean))
}

export function matches(clip: Clip, f: Filters): boolean {
  const window = RANGES.find(r => r.id === f.range)!.seconds
  if (window && clip.timestamp < Date.now() / 1000 - window) return false
  // Picking the News topic is asking for news, so then the older ones show too.
  if (!f.topics.includes('News') && isOldNews(clip)) return false
  if (f.languages.length) {
    const code = languageOf(clip)
    if (!code || !f.languages.includes(code)) return false
  }
  if (f.topics.length) {
    const words = wordsIn(clip)
    return f.topics.some(topic => {
      const subs = f.subs[topic] ?? []
      const terms = subs.length ? subs : [topic, ...(TOPICS.find(t => t.name === topic)?.subs ?? [])]
      return terms.some(t => termsFor(t).some(w => words.has(w)))
    })
  }
  return true
}

/** "Topics", "Sports · Football", "2 topics · 1 lang". */
export function topicsLabel(f: Filters): string {
  let label = 'Topics'
  if (f.topics.length === 1) {
    const subs = f.subs[f.topics[0]] ?? []
    label = subs.length ? `${f.topics[0]} · ${subs.join(', ')}` : f.topics[0]
  } else if (f.topics.length > 1) label = `${f.topics.length} topics`
  if (f.languages.length) label += ` · ${f.languages.length} lang`
  return label.length > 18 ? label.slice(0, 17) + '…' : label
}

export const isDefault = (f: Filters) => !f.topics.length && !f.languages.length && f.range === 'any'
