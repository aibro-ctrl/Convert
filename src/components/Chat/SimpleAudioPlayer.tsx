import React, { useState, useRef, useEffect, useMemo } from 'react';
import { Play, Pause } from '../ui/icons';
import { fixMediaUrl } from '../../utils/urlFix';
import { formatDuration } from '../../utils/messagePreview';

interface SimpleAudioPlayerProps {
  src: string;
}

const WAVE_BARS = [6, 10, 16, 9, 20, 13, 7, 17, 22, 12, 8, 15, 19, 11, 6, 14, 18, 9, 13, 7, 16, 10, 6];

/** Compact voice-note player: round play button, clickable waveform, time and playback speed. */
export function SimpleAudioPlayer({ src }: SimpleAudioPlayerProps) {
  const fixedSrc = useMemo(() => fixMediaUrl(src), [src]);
  const audioRef = useRef<HTMLAudioElement>(null);
  const [isPlaying, setIsPlaying] = useState(false);
  const [currentTime, setCurrentTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [rate, setRate] = useState(1);

  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;
    const onTime = () => setCurrentTime(audio.currentTime);
    const onMeta = () => setDuration(isFinite(audio.duration) ? audio.duration : 0);
    audio.addEventListener('timeupdate', onTime);
    audio.addEventListener('loadedmetadata', onMeta);
    audio.addEventListener('durationchange', onMeta);
    return () => {
      audio.removeEventListener('timeupdate', onTime);
      audio.removeEventListener('loadedmetadata', onMeta);
      audio.removeEventListener('durationchange', onMeta);
    };
  }, [fixedSrc]);

  const togglePlay = () => {
    const audio = audioRef.current;
    if (!audio) return;
    if (isPlaying) {
      audio.pause();
    } else {
      audio.playbackRate = rate;
      void audio.play().catch(() => setIsPlaying(false));
    }
  };

  const cycleRate = () => {
    const next = rate === 1 ? 1.5 : rate === 1.5 ? 2 : 1;
    setRate(next);
    if (audioRef.current) audioRef.current.playbackRate = next;
  };

  const seekFromEvent = (e: React.MouseEvent<HTMLDivElement>) => {
    const audio = audioRef.current;
    if (!audio || !duration) return;
    const rect = e.currentTarget.getBoundingClientRect();
    const ratio = Math.min(1, Math.max(0, (e.clientX - rect.left) / rect.width));
    audio.currentTime = ratio * duration;
    setCurrentTime(ratio * duration);
  };

  const progress = duration > 0 ? Math.min(1, currentTime / duration) : 0;
  const activeBars = Math.round(progress * WAVE_BARS.length);

  return (
    <div className="cv-voice">
      <audio
        ref={audioRef}
        src={fixedSrc}
        preload="metadata"
        onEnded={() => { setIsPlaying(false); setCurrentTime(0); }}
        onPause={() => setIsPlaying(false)}
        onPlay={() => setIsPlaying(true)}
        onError={(e) => console.error('Audio playback error:', e, 'URL:', fixedSrc)}
      />
      <button type="button" className="cv-voice__play" onClick={togglePlay} aria-label={isPlaying ? 'Пауза' : 'Воспроизвести голосовое'}>
        {isPlaying ? <Pause /> : <Play />}
      </button>
      <div className="cv-voice__body">
        <div className="cv-voice__wave" onClick={seekFromEvent} role="slider" aria-label="Позиция воспроизведения" aria-valuemin={0} aria-valuemax={Math.round(duration)} aria-valuenow={Math.round(currentTime)} tabIndex={0}>
          {WAVE_BARS.map((h, i) => (
            <span key={i} className={`cv-voice__bar${i < activeBars ? ' is-played' : ''}`} style={{ height: h }} />
          ))}
        </div>
        <div className="cv-voice__meta">
          <span>{formatDuration(currentTime)} / {formatDuration(duration)}</span>
          <span className="cv-voice__dot">·</span>
          <span>Голосовое</span>
        </div>
      </div>
      <button type="button" className="cv-voice__rate" onClick={cycleRate} aria-label={`Скорость воспроизведения ${rate}×`}>{rate}×</button>
    </div>
  );
}
