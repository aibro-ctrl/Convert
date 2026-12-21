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

  // Позиционирование - окно открывается над строкой ввода сообщения (как в Telegram)
  const safePosition = useMemo(() => {
    const viewportWidth = window.innerWidth;
    const viewportHeight = window.innerHeight;
    const padding = 16;
    
    // Компактное окно эмодзи - фиксированный размер
    const pickerWidth = 360;
    const pickerHeight = 450;
    
    // Если позиция не передана, открываем над строкой ввода (снизу экрана)
    if (!position || position.x === 0 || position.y === 0) {
      return {
        bottom: '80px', // Высота строки ввода + отступ
        right: `${padding}px`,
        width: `${pickerWidth}px`,
        height: `${pickerHeight}px`,
        maxHeight: `${pickerHeight}px`,
        transform: 'none'
      };
    }

    // Вычисляем позицию относительно кнопки эмодзи в строке ввода
    // position.x - это правый край кнопки, position.y - это нижний край кнопки (нижний край строки ввода)
    const buttonRight = position.x;
    const inputBarBottom = position.y; // Нижний край строки ввода (в пикселях от верха экрана)
    
    // Открываем окно НАД строкой ввода (вверх от неё)
    // Вычисляем правую позицию (от правого края экрана)
    let right = viewportWidth - buttonRight;
    
    // Выравниваем по правому краю кнопки, но не выходим за границы
    if (right + pickerWidth > viewportWidth - padding) {
      right = viewportWidth - pickerWidth - padding;
    }
    if (right < padding) {
      right = padding;
    }
    
    // Позиция снизу - от нижнего края строки ввода вверх (над строкой ввода)
    // inputBarBottom - это Y координата нижнего края строки ввода от верха экрана
    // bottom - это расстояние от нижнего края экрана, поэтому: viewportHeight - inputBarBottom
    let bottom = viewportHeight - inputBarBottom + padding; // Отступ над строкой ввода
    
    // Проверяем, не выходит ли за верхнюю границу
    const spaceAbove = viewportHeight - inputBarBottom; // Пространство над строкой ввода
    if (spaceAbove < pickerHeight + padding) {
      // Если не помещается вверх, открываем вниз от строки ввода (под ней)
      bottom = viewportHeight - inputBarBottom - pickerHeight - padding;
      // Если и вниз не помещается, прижимаем к верхней границе
      if (bottom < padding) {
        bottom = viewportHeight - pickerHeight - padding;
      }
    }
    
    // Минимальная позиция снизу
    if (bottom < padding) {
      bottom = padding;
    }
    
    return {
      bottom: `${bottom}px`,
      right: `${right}px`,
      width: `${pickerWidth}px`,
      height: `${pickerHeight}px`,
      maxHeight: `${pickerHeight}px`,
      transform: 'none'
    };
  }, [position]);

  return (
    <>
      <div className="fixed inset-0 z-[60]" onClick={onClose} aria-hidden="true" />
      <div
        className="cv-emoji"
        role="dialog"
        aria-label="Выбор эмодзи"
        style={{ ...safePosition, transformOrigin: 'bottom right' }}
      >
        <div className="cv-emoji__head">
          <div className="cv-emoji__search">
            <Search />
            <input
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
              placeholder="Поиск эмодзи…"
              aria-label="Поиск эмодзи"
              autoFocus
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
