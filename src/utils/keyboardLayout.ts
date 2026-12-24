/**
 * Punto-style text fixer: converts Latin text typed on the English layout into Russian,
 * fixes common typos and tidies punctuation/spacing.
 */

const enToRu: Record<string, string> = {
  q: 'й', w: 'ц', e: 'у', r: 'к', t: 'е', y: 'н', u: 'г', i: 'ш', o: 'щ', p: 'з',
  '[': 'х', ']': 'ъ', a: 'ф', s: 'ы', d: 'в', f: 'а', g: 'п', h: 'р', j: 'о', k: 'л', l: 'д',
  ';': 'ж', "'": 'э', z: 'я', x: 'ч', c: 'с', v: 'м', b: 'и', n: 'т', m: 'ь',
  ',': 'б', '.': 'ю', '/': '.', '`': 'ё', '?': ',', '&': '?', '@': '"', '#': '№',
  '$': ';', '^': ':', '<': 'б', '>': 'ю', '~': 'Ё',
};

const enToRuUpper: Record<string, string> = {
  Q: 'Й', W: 'Ц', E: 'У', R: 'К', T: 'Е', Y: 'Н', U: 'Г', I: 'Ш', O: 'Щ', P: 'З',
  '{': 'Х', '}': 'Ъ', A: 'Ф', S: 'Ы', D: 'В', F: 'А', G: 'П', H: 'Р', J: 'О', K: 'Л', L: 'Д',
  ':': 'Ж', '"': 'Э', Z: 'Я', X: 'Ч', C: 'С', V: 'М', B: 'И', N: 'Т', M: 'Ь',
};

const commonRussianWords = new Set([
  'привет', 'здравствуй', 'здравствуйте', 'пока', 'спасибо', 'пожалуйста', 'извини', 'извините',
  'да', 'нет', 'хорошо', 'плохо', 'нормально', 'отлично', 'сегодня', 'завтра', 'вчера', 'сейчас', 'потом',
  'как', 'дела', 'где', 'когда', 'что', 'кто', 'почему', 'зачем', 'какой', 'какая', 'какое', 'какие',
  'это', 'то', 'тут', 'там', 'здесь', 'туда', 'сюда', 'ещё', 'уже', 'тоже', 'очень', 'просто',
  'я', 'ты', 'он', 'она', 'оно', 'мы', 'вы', 'они', 'меня', 'тебя', 'его', 'её', 'нас', 'вас', 'их',
  'мой', 'твой', 'наш', 'ваш', 'свой', 'моя', 'твоя', 'наша', 'ваша',
  'быть', 'есть', 'был', 'была', 'было', 'были', 'буду', 'будешь', 'будет', 'будем', 'будете', 'будут',
  'делать', 'делаю', 'делаешь', 'делает', 'делаем', 'делаете', 'делают', 'сделать', 'сделал', 'сделала',
  'идти', 'иду', 'идёшь', 'идешь', 'идёт', 'идет', 'идём', 'идем', 'идут', 'пойти', 'прийти', 'приду',
  'говорить', 'говорю', 'говоришь', 'говорит', 'говорим', 'говорите', 'говорят', 'сказать', 'сказал', 'скажи',
  'знать', 'знаю', 'знаешь', 'знает', 'знаем', 'знаете', 'знают', 'понимать', 'понимаю', 'понимаешь', 'понял',
  'хотеть', 'хочу', 'хочешь', 'хочет', 'хотим', 'хотите', 'хотят', 'любить', 'люблю', 'любишь', 'любит',
  'мочь', 'могу', 'можешь', 'может', 'можем', 'можете', 'могут', 'нужно', 'надо', 'должен', 'должна', 'должны',
  'можно', 'нельзя', 'хороший', 'плохой', 'большой', 'маленький', 'новый', 'старый', 'молодой', 'красивый',
  'день', 'ночь', 'утро', 'вечер', 'неделя', 'месяц', 'год', 'час', 'минута', 'секунда', 'время',
  'дом', 'работа', 'школа', 'университет', 'друг', 'подруга', 'друзья', 'ребята', 'человек', 'люди',
  'любовь', 'жизнь', 'счастье', 'радость', 'еда', 'вода', 'хлеб', 'молоко', 'мясо', 'рыба', 'овощи', 'кофе', 'чай',
  'машина', 'автобус', 'поезд', 'самолёт', 'самолет', 'корабль', 'город', 'деревня', 'страна', 'мир', 'земля', 'небо',
  'солнце', 'луна', 'звезда', 'дождь', 'снег', 'ветер', 'деньги', 'телефон', 'сообщение', 'звонок', 'звонки',
  'и', 'или', 'но', 'а', 'чтобы', 'потому', 'если', 'когда', 'в', 'на', 'под', 'над', 'за', 'перед', 'около', 'между',
  'к', 'от', 'до', 'из', 'с', 'без', 'для', 'про', 'по', 'у', 'о', 'об', 'во', 'со', 'ко', 'не', 'ни',
  'неделю', 'минуту', 'секунду', 'дома', 'работе', 'школе', 'университете', 'сейчас', 'сегодня',
]);

const explicitTypos: Record<string, string> = {
  превет: 'привет', превед: 'привет', привт: 'привет', приветик: 'приветик',
  здраствуй: 'здравствуй', здраствуйте: 'здравствуйте', здравуствуй: 'здравствуй',
  пожалуста: 'пожалуйста', пожалуйсто: 'пожалуйста', пажалуйста: 'пожалуйста',
  спосибо: 'спасибо', спсаибо: 'спасибо', болшое: 'большое', болшая: 'большая', сечас: 'сейчас', щас: 'сейчас', счас: 'сейчас',
  сегодя: 'сегодня', севодня: 'сегодня', завтро: 'завтра', вчира: 'вчера',
  канечно: 'конечно', конешно: 'конечно', харашо: 'хорошо', хоршо: 'хорошо',
  чё: 'что', чо: 'что', че: 'что', ниче: 'ничего', ничё: 'ничего',
  тож: 'тоже', тоже: 'тоже', токо: 'только', толко: 'только',
  сколко: 'сколько', скока: 'сколько', когдо: 'когда', куда: 'куда',
  любоф: 'любовь', жизьнь: 'жизнь', жизь: 'жизнь',
  adress: 'address', recieve: 'receive', teh: 'the', thier: 'their', definately: 'definitely',
  seperate: 'separate', occured: 'occurred', wich: 'which', dont: "don't", cant: "can't",
};

const commonEnglishWords = new Set([
  'the', 'and', 'you', 'are', 'for', 'with', 'that', 'this', 'have', 'from', 'they', 'what', 'when', 'where',
  'hello', 'hi', 'thanks', 'thank', 'please', 'sorry', 'yes', 'no', 'good', 'bad', 'today', 'tomorrow', 'yesterday',
  'how', 'who', 'why', 'why', 'can', 'will', 'would', 'should', 'could', 'about', 'there', 'their', 'your', 'our',
  'message', 'call', 'phone', 'time', 'day', 'night', 'morning', 'evening', 'friend', 'friends', 'work', 'home',
  'world', 'test', 'is', 'it', 'be', 'to', 'of', 'in', 'on', 'at', 'my', 'me', 'we', 'he', 'she', 'do', 'does', 'did',
  'not', 'so', 'if', 'then', 'there', 'here', 'now', 'today', 'ok', 'okay', 'see', 'you', 'later', 'love', 'like',
]);

function isLatinLetter(ch: string): boolean {
  return /[A-Za-z]/.test(ch);
}
function isCyrillicLetter(ch: string): boolean {
  return /[А-Яа-яЁё]/.test(ch);
}

function layoutToRussian(text: string): string {
  let out = '';
  for (const ch of text) {
    out += enToRu[ch] ?? enToRuUpper[ch] ?? ch;
  }
  return out;
}

function levenshtein(a: string, b: string): number {
  const m = a.length;
  const n = b.length;
  const prev = new Array<number>(n + 1);
  const cur = new Array<number>(n + 1);
  for (let j = 0; j <= n; j++) prev[j] = j;
  for (let i = 1; i <= m; i++) {
    cur[0] = i;
    for (let j = 1; j <= n; j++) {
      cur[j] = Math.min(
        prev[j] + 1,
        cur[j - 1] + 1,
        prev[j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1),
      );
    }
    for (let j = 0; j <= n; j++) prev[j] = cur[j];
  }
  return prev[n];
}

function preserveCase(source: string, replacement: string): string {
  const first = source[0];
  if (first && first === first.toUpperCase() && first !== first.toLowerCase()) {
    return replacement.charAt(0).toUpperCase() + replacement.slice(1);
  }
  return replacement;
}

function closestWord(word: string, dictionary: Set<string>, maxDistance: number): string | null {
  const lower = word.toLowerCase();
  if (dictionary.has(lower)) return null;
  if (lower.length < 4) return null;
  let best: string | null = null;
  let bestDistance = maxDistance + 1;
  for (const candidate of dictionary) {
    if (Math.abs(candidate.length - lower.length) > maxDistance) continue;
    const d = levenshtein(lower, candidate);
    if (d < bestDistance && d <= maxDistance) {
      bestDistance = d;
      best = candidate;
    }
  }
  return best;
}

function fixWords(text: string): string {
  return text.replace(/[\p{L}][\p{L}'’-]*/gu, (word) => {
    const hasCyrillic = /[А-Яа-яЁё]/.test(word);
    const hasLatin = /[A-Za-z]/.test(word);
    if (!hasCyrillic && !hasLatin) return word;
    if (hasLatin && hasCyrillic) return word;
    const lower = word.toLowerCase();
    if (hasCyrillic) {
      const explicit = explicitTypos[lower];
      if (explicit) return preserveCase(word, explicit);
      const closest = closestWord(word, commonRussianWords, 1);
      return closest ? preserveCase(word, closest) : word;
    }
    const explicit = explicitTypos[lower];
    if (explicit) return preserveCase(word, explicit);
    if (lower.length >= 4) {
      const closest = closestWord(word, commonEnglishWords, 1);
      if (closest) return preserveCase(word, closest);
    }
    return word;
  });
}

function tidyPunctuation(text: string): string {
  return text
    // Collapse runs of spaces/tabs but keep line breaks.
    .replace(/[ \t]{2,}/g, ' ')
    .replace(/[ \t]+\n/g, '\n')
    .replace(/\n[ \t]+/g, '\n')
    // Space after sentence punctuation when it is glued to the next word.
    .replace(/([.,!?;:])(?=[А-Яа-яЁёA-Za-z])/g, '$1 ')
    .replace(/ +([.,!?;:])/g, '$1')
    .trim();
}

/**
 * Fixes text typed in the wrong keyboard layout, common typos and punctuation spacing.
 * Russian text is never auto-translated into Latin; Latin-only text is converted to Russian.
 */
export function quickFix(text: string): string {
  if (!text || !text.trim()) return text || '';
  let result = text;
  const hasCyrillic = /[А-Яа-яЁё]/.test(result);
  const hasLatin = /[A-Za-z]/.test(result);
  if (hasLatin && !hasCyrillic) {
    const rawWords = (result.toLowerCase().match(/[a-z]+/g) || []);
    const mapped = layoutToRussian(result);
    const mappedWords = (mapped.toLowerCase().match(/[а-яё]+/g) || []);
    const englishScore = rawWords.filter((w) => commonEnglishWords.has(w) || explicitTypos[w]).length;
    const russianScore = mappedWords.filter((w) => commonRussianWords.has(w) || explicitTypos[w]).length;
    // Real English words should stay English; a mis-typed Russian phrase maps to known Russian words.
    const looksLikeMisplacedRussian = russianScore > englishScore || (russianScore > 0 && englishScore === 0);
    if (looksLikeMisplacedRussian || (englishScore === 0 && russianScore === 0 && /[?&,.;\[\]`]/.test(result))) {
      result = mapped;
    }
  }
  result = fixWords(result);
  result = tidyPunctuation(result);
  return result;
}

/** Kept for compatibility with earlier UI code. */
export function convertLayout(
  text: string,
  _fromLayout: 'en' | 'ru' | 'auto' = 'auto',
  _toLayout: 'en' | 'ru' | 'auto' = 'auto',
): string {
  return text ? layoutToRussian(text) : text;
}
