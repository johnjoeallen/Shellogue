-- Chats opened before chats could be numbered were all called "New conversation on <host>". Give them the names new chats
-- get ("Chat 1", "Chat 2" ...), numbered in the order they were opened on each host account. Names a user chose are kept.
update conversation c
   set title = 'Chat ' || n.rn
  from (select id, row_number() over (partition by user_id, host_id, account order by created_at, id) as rn
          from conversation) n
 where c.id = n.id
   and c.title like 'New conversation on %';
