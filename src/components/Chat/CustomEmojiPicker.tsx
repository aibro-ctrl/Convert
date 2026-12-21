import React, { useState, useMemo } from 'react';
import { Search, X } from '../ui/icons';

interface CustomEmojiPickerProps {
  onEmojiSelect: (emoji: string) => void;
  onClose: () => void;
  position?: { x: number; y: number };
}

// Полный список популярных эмодзи, организованных по категориям
const EMOJI_CATEGORIES = {
  'Популярные': ['👍', '❤️', '😂', '😮', '😢', '🔥', '👏', '🙏', '🤔', '😍', '🤯', '😱', '😴', '🤮', '💯', '🎉', '🤝', '👎', '😁', '😘', '🤗', '😊', '😎', '🥳'],
  'Эмоции': ['😀', '😃', '😄', '😁', '😆', '😅', '🤣', '😂', '🙂', '🙃', '😉', '😊', '😇', '🥰', '😍', '🤩', '😘', '😗', '😚', '😙', '😋', '😛', '😜', '🤪', '😝', '🤑', '🤗', '🤭', '🤫', '🤔', '🤐', '🤨', '😐', '😑', '😶', '😏', '😒', '🙄', '😬', '🤥', '😌', '😔', '😪', '🤤', '😴', '😷', '🤒', '🤕', '🤢', '🤮', '🤧', '🥵', '🥶', '😶‍🌫️', '😵', '😵‍💫', '🤯', '🤠', '🥳', '😎', '🤓', '🧐'],
  'Жесты': ['👋', '🤚', '🖐', '✋', '🖖', '👌', '🤌', '🤏', '✌️', '🤞', '🤟', '🤘', '🤙', '👈', '👉', '👆', '🖕', '👇', '☝️', '👍', '👎', '✊', '👊', '🤛', '🤜', '👏', '🙌', '👐', '🤲', '🤝', '🙏', '✍️', '💪', '🦾', '🦿', '🦵', '🦶', '👂', '🦻', '👃'],
  'Животные': ['🐶', '🐱', '🐭', '🐹', '🐰', '🦊', '🐻', '🐼', '🐨', '🐯', '🦁', '🐮', '🐷', '🐽', '🐸', '🐵', '🙈', '🙉', '🙊', '🐒', '🐔', '🐧', '🐦', '🐤', '🐣', '🐥', '🦆', '🦅', '🦉', '🦇', '🐺', '🐗', '🐴', '🦄', '🐝', '🐛', '🦋', '🐌', '🐞', '🐜', '🦟', '🦗', '🕷', '🦂', '🐢', '🐍', '🦎', '🦖', '🦕', '🐙', '🦑', '🦐', '🦞', '🦀', '🐡', '🐠', '🐟', '🐬', '🐳', '🐋', '🦈', '🐊', '🐅', '🐆', '🦓', '🦍', '🦧', '🦣', '🐘', '🦛', '🦏', '🐪', '🐫', '🦒', '🦘', '🦬', '🐃', '🐂', '🐄', '🐎', '🐖', '🐏', '🐑', '🦙', '🐐', '🦌', '🐕', '🐩', '🦮', '🐕‍🦺', '🐈', '🐈‍⬛'],
  'Еда': ['🍏', '🍎', '🍐', '🍊', '🍋', '🍌', '🍉', '🍇', '🍓', '🍈', '🍒', '🍑', '🥭', '🍍', '🥥', '🥝', '🍅', '🍆', '🥑', '🥦', '🥬', '🥒', '🌶', '🌽', '🥕', '🥔', '🍠', '🥐', '🥯', '🍞', '🥖', '🥨', '🧀', '🥚', '🍳', '🥞', '🥓', '🥩', '🍗', '🍖', '🦴', '🌭', '🍔', '🍟', '🍕', '🥪', '🥙', '🌮', '🌯', '🥗', '🥘', '🥫', '🍝', '🍜', '🍲', '🍛', '🍣', '🍱', '🥟', '🦪', '🍤', '🍙', '🍚', '🍘', '🍥', '🥠', '🥮', '🍢', '🍡', '🍧', '🍨', '🍦', '🥧', '🍰', '🎂', '🍮', '🍭', '🍬', '🍫', '🍿', '🍩', '🍪', '🌰', '🥜', '🍯', '🥛', '🍼', '☕️', '🍵', '🥤', '🍶', '🍺', '🍻', '🥂', '🍷', '🥃', '🍸', '🍹', '🧃', '🧉', '🧊'],
  'Активности': ['⚽️', '🏀', '🏈', '⚾️', '🥎', '🎾', '🏐', '🏉', '🥏', '🎱', '🏓', '🏸', '🥅', '🏒', '🏑', '🏏', '🥍', '🏹', '🎣', '🥊', '🥋', '🎽', '🛹', '🛷', '⛸', '🥌', '🎿', '⛷', '🏂', '🏋️‍♀️', '🏋️', '🏋️‍♂️', '🤼‍♀️', '🤼', '🤼‍♂️', '🤸‍♀️', '🤸', '🤸‍♂️', '⛹️‍♀️', '⛹️', '⛹️‍♂️', '🤺', '🤾‍♀️', '🤾', '🤾‍♂️', '🏌️‍♀️', '🏌️', '🏌️‍♂️', '🏇', '🧘‍♀️', '🧘', '🧘‍♂️', '🏄‍♀️', '🏄', '🏄‍♂️', '🏊‍♀️', '🏊', '🏊‍♂️', '🤽‍♀️', '🤽', '🤽‍♂️', '🚣‍♀️', '🚣', '🚣‍♂️', '🧗‍♀️', '🧗', '🧗‍♂️', '🚵‍♀️', '🚵', '🚵‍♂️', '🚴‍♀️', '🚴', '🚴‍♂️', '🏆', '🥇', '🥈', '🥉', '🏅', '🎖', '🏵', '🎗', '🎫', '🎟', '🎪', '🤹‍♀️', '🤹', '🤹‍♂️', '🎭', '🩰', '🎨', '🎬', '🎤', '🎧', '🎼', '🎹', '🥁', '🎷', '🎺', '🎸', '🪕', '🎻', '🎲', '♟️', '🎯', '🎳', '🎮', '🎰', '🧩'],
  'Символы': ['❤️', '🧡', '💛', '💚', '💙', '💜', '🖤', '🤍', '🤎', '💔', '❣️', '💕', '💞', '💓', '💗', '💖', '💘', '💝', '💟', '☮️', '✝️', '☪️', '🕉', '☸️', '✡️', '🔯', '🕎', '☯️', '☦️', '🛐', '⛎', '♈️', '♉️', '♊️', '♋️', '♌️', '♍️', '♎️', '♏️', '♐️', '♑️', '♒️', '♓️', '🆔', '⚛️', '🉑', '☢️', '☣️', '📴', '📳', '🈶', '🈚️', '🈸', '🈺', '🈷️', '✴️', '🆚', '💮', '🉐', '㊙️', '㊗️', '🈴', '🈵', '🈹', '🈲', '🅰️', '🅱️', '🆎', '🆑', '🅾️', '🆘', '❌', '⭕️', '🛑', '⛔️', '📛', '🚫', '💯', '💢', '♨️', '🚷', '🚯', '🚳', '🚱', '🔞', '📵', '🚭', '❗️', '❓', '❕', '❔', '‼️', '⁉️', '🔅', '🔆', '〽️', '⚠️', '🚸', '🔱', '⚜️', '🔰', '♻️', '✅', '🈯️', '💹', '❇️', '✳️', '❎', '🌐', '💠', 'Ⓜ️', '🌀', '💤', '🏧', '🚾', '♿️', '🅿️', '🈳', '🈂️', '🛂', '🛃', '🛄', '🛅', '🚹', '🚺', '🚼', '🚻', '🚮', '🎦', '📶', '🈁', '🔣', 'ℹ️', '🔤', '🔡', '🔠', '🆖', '🆗', '🆙', '🆒', '🆕', '🆓', '0️⃣', '1️⃣', '2️⃣', '3️⃣', '4️⃣', '5️⃣', '6️⃣', '7️⃣', '8️⃣', '9️⃣', '🔟', '🔢', '#️⃣', '*️⃣', '▶️', '⏸', '⏯', '⏹', '⏺', '⏭', '⏮', '⏩', '⏪', '⏫', '⏬', '◀️', '🔼', '🔽', '➡️', '⬅️', '⬆️', '⬇️', '↗️', '↘️', '↙️', '↖️', '↕️', '↔️', '↪️', '↩️', '⤴️', '⤵️', '🔀', '🔁', '🔂', '🔃', '🔄', '🔅', '🔆', '🎵', '🎶', '➕', '➖', '➗', '✖️', '💲', '💱', '™️', '©️', '®️', '〰️', '➰', '➿', '🔚', '🔙', '🔛', '🔜', '🔝', '✔️', '☑️', '🔘', '🔴', '🟠', '🟡', '🟢', '🔵', '🟣', '⚫️', '⚪️', '🟤', '🔺', '🔻', '🔸', '🔹', '🔶', '🔷', '🔳', '🔲', '▪️', '▫️', '◾️', '◽️', '◼️', '◻️', '🟥', '🟧', '🟨', '🟩', '🟦', '🟪', '⬛️', '⬜️', '🟫', '🔈', '🔇', '🔉', '🔊', '🔔', '🔕', '📣', '📢', '👁‍🗨', '💬', '💭', '🗯', '♠️', '♣️', '♥️', '♦️', '🃏', '🎴', '🀄️', '🕐', '🕑', '🕒', '🕓', '🕔', '🕕', '🕖', '🕗', '🕘', '🕙', '🕚', '🕛', '🕜', '🕝', '🕞', '🕟', '🕠', '🕡', '🕢', '🕣', '🕤', '🕥', '🕦', '🕧']
};

// Поисковые синонимы для популярных эмодзи (русские и английские)
const EMOJI_KEYWORDS: Record<string, string> = {
  '👍': 'палец вверх лайк like thumbs up ok хорошо отлично', '👎': 'палец вниз дизлайк dislike', '❤️': 'сердце любовь heart love',
  '😂': 'смех слёзы смешно laugh funny', '😮': 'удивление wow', '😢': 'плач грусть sad cry', '🔥': 'огонь огонь flame fire',
  '👏': 'аплодисменты хлопать clap bravo', '🙏': 'спасибо пожалуйста pray thanks', '🤔': 'думать размышление think hmm',
  '😍': 'влюблён восхищение love eyes', '🤯': 'взрыв мозга шок mind blown', '😱': 'страх ужас scream', '😴': 'сон спать sleep',
  '🎉': 'праздник поздравляю party celebrate', '🤝': 'рукопожатие договорились handshake deal', '😁': 'улыбка grin', '😘': 'поцелуй kiss',
  '🤗': 'объятия hug', '😊': 'улыбка улыбка smile', '😎': 'крутой очки cool', '🥳': 'праздник вечеринка party',
  '👋': 'привет пока hello bye', '👌': 'окей ок ok', '✌️': 'мир победа peace victory', '💪': 'сила мышцы strong', '🙈': 'обезьяна стыд monkey',
  '💯': 'сто процентов hundred', '✅': 'галочка готово check done', '❌': 'крест ошибка нет cross no', '⚠️': 'внимание предупреждение warning',
  '☕️': 'кофе чай coffee', '🍕': 'пицца pizza', '🍔': 'бургер burger', '🎂': 'торт день рождения cake', '🎁': 'подарок gift',
  '⚽️': 'футбол мяч football', '🏆': 'кубок победа trophy', '🎮': 'игры геймпад game', '🎵': 'музыка нота music', '💬': 'сообщение чат chat',
  '💤': 'сон zzz sleep', '🚀': 'ракета старт rocket', '⭐️': 'звезда star', '💔': 'разбитое сердце breakup', '😭': 'плач слёзы cry',
};

export function CustomEmojiPicker({ onEmojiSelect, onClose, position }: CustomEmojiPickerProps) {
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedCategory, setSelectedCategory] = useState<string>('Популярные');

  // Фильтрация эмодзи по поисковому запросу
  const filteredEmojis = useMemo(() => {
    if (!searchQuery.trim()) {
      return EMOJI_CATEGORIES[selectedCategory as keyof typeof EMOJI_CATEGORIES] || [];
    }

    const q = searchQuery.trim().toLowerCase();
    const allEmojis: string[] = [];
    Object.values(EMOJI_CATEGORIES).forEach(category => {
      for (const emoji of category) if (!allEmojis.includes(emoji)) allEmojis.push(emoji);
    });
    return allEmojis.filter((emoji) => emoji.includes(q) || (EMOJI_KEYWORDS[emoji] || '').toLowerCase().includes(q));
  }, [searchQuery, selectedCategory]);

  const categories = Object.keys(EMOJI_CATEGORIES);

  // Anchored above the composer button and always clamped to the visible viewport.
  // On phones the picker becomes a compact sheet above the input; we never autofocus the
  // search field so the on-screen keyboard does not shift the window while it is opening.
  const safePosition = useMemo(() => {
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const pad = 12;
    const mobile = vw <= 600;
    const width = mobile ? vw - pad * 2 : Math.min(368, vw - pad * 2);
    const height = mobile ? Math.min(360, Math.max(240, vh * 0.46)) : Math.min(440, Math.max(260, vh - pad * 2));
    let left: number;
    let top: number;
    if (mobile || !position || !position.x || !position.y) {
      left = mobile ? pad : vw - width - pad;
      top = vh - height - (mobile ? 78 : 92);
    } else {
      left = position.x - width;
      top = position.y - height - 12;
    }
    left = Math.min(Math.max(pad, left), Math.max(pad, vw - width - pad));
    top = Math.min(Math.max(pad, top), Math.max(pad, vh - height - pad));
    return { left: `${left}px`, top: `${top}px`, width: `${width}px`, height: `${height}px`, right: 'auto', bottom: 'auto' };
  }, [position]);

  return (
    <>
      <div className="fixed inset-0 z-[60]" onClick={onClose} aria-hidden="true" />
      <div
        className="cv-emoji"
        role="dialog"
        aria-label="Выбор эмодзи"
        style={safePosition}
      >
        <div className="cv-emoji__head">
          <div className="cv-emoji__search">
            <Search />
            <input
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
              placeholder="Поиск эмодзи…"
              aria-label="Поиск эмодзи"
            />
            {searchQuery && (
              <button type="button" className="cv-icon-btn" style={{ width: 26, height: 26 }} onClick={() => setSearchQuery('')} aria-label="Очистить поиск">
                <X style={{ width: 14, height: 14 }} />
              </button>
            )}
          </div>
          {!searchQuery && (
            <div className="cv-emoji__tabs" role="tablist">
              {categories.map((category) => (
                <button
                  key={category}
                  type="button"
                  role="tab"
                  aria-selected={selectedCategory === category}
                  className={`cv-emoji__tab${selectedCategory === category ? ' is-active' : ''}`}
                  onClick={() => setSelectedCategory(category)}
                >
                  {category}
                </button>
              ))}
            </div>
          )}
        </div>
        <div className="cv-emoji__grid">
          {filteredEmojis.length === 0 ? (
            <div className="cv-emoji__empty">Эмодзи не найдены</div>
          ) : (
            filteredEmojis.map((emoji, index) => (
              <button
                key={`${emoji}-${index}`}
                type="button"
                className="cv-emoji__item"
                aria-label={emoji}
                onClick={() => {
                  onEmojiSelect(emoji);
                  onClose();
                }}
              >
                {emoji}
              </button>
            ))
          )}
        </div>
      </div>
    </>
  );
}
