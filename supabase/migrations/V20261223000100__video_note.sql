-- Round video messages ("кружки") use their own message type so clients can render them
-- as circular players and previews never show a raw file URL.
alter table messages drop constraint if exists messages_type_check;
alter table messages add constraint messages_type_check
    check (type in ('text', 'audio', 'video', 'video_note', 'voice', 'image', 'file', 'poll', 'system'));
