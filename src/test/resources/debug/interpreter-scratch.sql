-- Схема для сверки интерпретатора с настоящим выполнением (см. InterpreterScratchTest).
-- Накатывается в пустую временную базу WIN1251.
create domain d_money as numeric(15,2);
create exception e_bad 'bad value';
create generator g_t;
create table t (id integer primary key, name varchar(20), amount d_money, d date);
create unique index ux_t_name on t(name);
create global temporary table g_tmp (x integer) on commit delete rows;
commit;
insert into t values (1, 'a', 10.5, '2020-01-01');
insert into t values (2, 'b', 20.25, '2020-02-01');
insert into t values (3, 'c', 30, '2020-03-01');
insert into t values (4, 'd', null, null);
commit;
set term ^ ;
create procedure p_loop (n integer) returns (i integer, s integer) as
begin
  i = 0; s = 0;
  while (i < n) do
  begin
    i = i + 1;
    s = s + i * 2;
    if (mod(i, 2) = 0) then suspend;
  end
end^
create procedure p_for (lim integer) returns (id integer, nm varchar(20), total d_money, cnt integer) as
  declare variable acc d_money = 0;
begin
  cnt = 0;
  outer_loop: for select id, name, coalesce(amount, 0) from t order by id into :id, :nm, :total do
  begin
    cnt = cnt + 1;
    if (id = 2) then continue outer_loop;
    acc = acc + total;
    if (acc > :lim) then leave outer_loop;
    total = acc;
    suspend;
  end
end^
create procedure p_err (mode integer) returns (code integer, msg varchar(100), nrows integer) as
begin
  code = 0; msg = 'ok';
  begin
    insert into t (id, name) values (100, 'tmp');
    if (mode = 1) then exception e_bad;
    if (mode = 2) then insert into t (id, name) values (101, 'a');
    if (mode = 3) then code = 1 / (mode - 3);
    when any do
    begin
      code = -1; msg = 'caught';
    end
  end
  select count(*) from t into :nrows;
end^
create procedure p_err2 (mode integer) returns (code integer, msg varchar(100)) as
begin
  code = 0;
  begin
    if (mode = 1) then exception e_bad 'custom ' || mode;
    when exception e_bad do begin code = 11; msg = 'bad'; end
    when any do begin code = 99; end
  end
end^
create procedure p_cur returns (id integer, nm varchar(20)) as
  declare c cursor for (select id, name from t where id > 1 order by id);
begin
  open c;
  while (1 = 1) do
  begin
    fetch c into :id, :nm;
    if (row_count = 0) then leave;
    suspend;
  end
  close c;
end^
create procedure p_inner (a integer, b integer = 5) returns (r integer, txt varchar(30)) as
begin
  r = a * b;
  txt = 'r=' || r;
end^
create procedure p_call (x integer) returns (r1 integer, r2 integer, t1 varchar(30)) as
  declare variable tmp integer;
begin
  execute procedure p_inner(x) returning_values :r1, :t1;
  execute procedure p_inner(x, 2) returning_values :r2, :t1;
  tmp = r1 + r2;
  r1 = tmp;
end^
create procedure p_dml returns (nid integer, upd integer, del integer, found varchar(20)) as
begin
  nid = gen_id(g_t, 1) + 1000;
  insert into t (id, name, amount) values (:nid, 'zz', 1.5) returning id into :nid;
  update t set amount = amount + 1 where id <= 3;
  upd = row_count;
  select name from t where id = :nid into :found;
  delete from t where id = :nid;
  del = row_count;
  select name from t where id = -1 into :found;
end^
create procedure p_expr (n integer) returns (r varchar(80), q d_money, dt date) as
  declare variable k integer;
begin
  k = case when n < 0 then -1 when n = 0 then 0 else 1 end;
  r = iif(k > 0, 'pos', 'nonpos') || ':' || upper('x') || ':' || cast(n as varchar(5));
  q = n * 1.234;
  dt = dateadd(day, n, date '2020-01-01');
  if (k = 0 or (q is null)) then r = r || '!';
  else if (n > 100) then r = r || '>';
  else r = r || '.';
end^
create procedure p_fail (x integer) returns (r integer) as
begin
  r = 1;
  if (x = 1) then exception e_bad 'boom';
  r = 2;
end^
create procedure p_fail_outer returns (r integer) as
begin
  execute procedure p_fail(1) returning_values :r;
end^
create procedure p_gen (n integer) returns (i integer, sq integer) as
begin
  i = 0;
  while (i < n) do
  begin
    i = i + 1;
    sq = i * i;
    suspend;
  end
end^
create procedure p_use_gen (n integer) returns (total integer, cnt integer) as
  declare variable a integer;
  declare variable b integer;
begin
  total = 0; cnt = 0;
  lp: for select i, sq from p_gen(:n) r into :a, :b do
  begin
    if (a = 3) then continue lp;
    if (a = 5) then leave lp;
    total = total + b;
    cnt = cnt + 1;
  end
end^
create procedure p_use_gen2 (n integer) returns (total integer) as
  declare variable a integer;
  declare variable b integer;
begin
  total = 0;
  for select sq as s, r.i from p_gen(:n) r into :b, :a do
    total = total + b * 100 + a;
end^
create procedure p_tmp (n integer) returns (r integer) as
begin
  insert into g_tmp values (:n);
  insert into g_tmp values (:n + 1);
  r = n;
end^
create procedure p_es (n integer) returns (a integer, b varchar(20), c integer, rc integer, d integer, ext integer, auto_cnt integer) as
  declare variable sql varchar(200);
  declare variable x integer;
begin
  execute statement 'select ' || :n || ' * 2 from rdb$database' into :a;
  sql = 'select name, id from t where id = :tid';
  execute statement (:sql) (tid := :n) into :b, :c;
  execute statement ('update t set amount = coalesce(amount, 0) + :inc where id <= 3') (inc := 1);
  rc = row_count;
  d = 0;
  for execute statement ('select id from t where id <= :m order by id') (m := :n) into :x do
    d = d + x;
  execute statement 'delete from t where id = 900' with autonomous transaction;
  execute statement ('insert into t (id, name) values (900, ''auto'')') with autonomous transaction;
  execute statement 'select count(*) from t where id = 900' on external 'localhost:/tmp/avf_scratch.fdb' as user 'SYSDBA' password 'masterkey' into :ext;
  select count(*) from t where id = 900 into :auto_cnt;
end^
create procedure p_ext returns (c1 integer, c2 integer, c3 integer) as
begin
  execute statement ('insert into t (id, name) values (901, ''ext'')')
    on external 'localhost:/tmp/avf_scratch.fdb' as user 'SYSDBA' password 'masterkey';
  execute statement 'select count(*) from t where id = 901'
    on external 'localhost:/tmp/avf_scratch.fdb' as user 'SYSDBA' password 'masterkey' into :c1;
  select count(*) from t where id = 901 into :c2;
  execute statement 'select count(*) from t where id = 901'
    on external 'localhost:/tmp/avf_scratch.fdb' as user 'SYSDBA' password 'masterkey' with autonomous transaction into :c3;
end^
create procedure p_touch returns (nid integer) as
begin
  insert into t (id, name) values (200, 'nest');
  select count(*) from t where id = 200 into :nid;
end^
create procedure p_auto (mode integer) returns (before_cnt integer, after_cnt integer, msg varchar(30)) as
begin
  msg = 'ok';
  select count(*) from t where id = 300 + :mode into :before_cnt;
  begin
    in autonomous transaction do
    begin
      insert into t (id, name) values (300 + :mode, 'auto' || :mode);
      if (mode = 1) then exception e_bad;
    end
    when any do msg = 'caught';
  end
  select count(*) from t where id = 300 + :mode into :after_cnt;
end^
create procedure p_es_auto (d integer) returns (before_v d_money, upd d_money, seen d_money) as
begin
  select amount from t where id = 1 into :before_v;
  execute statement ('update t set amount = amount + :d where id = 1 returning amount') (d := :d)
    with autonomous transaction into :upd;
  select amount from t where id = 1 into :seen;
end^
create procedure p_local (n integer) returns (total integer, cnt integer, f integer, txt varchar(40)) as
  declare variable i integer = 0;
  declare procedure add_it (a integer, b integer = 10) returns (s integer) as
  begin
    s = a + b;
  end
  declare procedure gen (lim integer) returns (v integer) as
    declare variable k integer = 0;
  begin
    while (k < lim) do
    begin
      k = k + 1;
      v = k * k;
      suspend;
    end
  end
  declare procedure twice (x integer) returns (y integer) as
  begin
    execute procedure add_it(:x, :x) returning_values :y;
  end
  declare procedure fact (x integer) returns (r integer) as
    declare variable t integer;
  begin
    if (x <= 1) then
      r = 1;
    else
    begin
      execute procedure fact(:x - 1) returning_values :t;
      r = x * t;
    end
  end
begin
  total = 0;
  cnt = 0;
  execute procedure add_it(n) returning_values :total;
  for select v from gen(:n) into :i do
  begin
    total = total + i;
    cnt = cnt + 1;
  end
  execute procedure twice(:total) returning_values :total;
  execute procedure fact(:n + 2) returning_values :f;
  txt = 'total=' || total;
end^
create procedure p_local_fn (n integer) returns (a integer, b varchar(30), c integer, d integer) as
  declare function sq(x integer) returns integer as
  begin
    return x * x;
  end
  declare function tag(x integer, pre varchar(10) = 'v') returns varchar(30) as
  begin
    return pre || '-' || sq(x);
  end
  declare function fib(k integer) returns integer as
  begin
    if (k < 2) then
      return k;
    return fib(k - 1) + fib(k - 2);
  end
begin
  a = sq(n) + sq(2);
  b = tag(n);
  c = fib(n + 4);
  if (sq(n) > 10) then
    d = 1;
  else
    d = 0;
end^
create function f_sq (x integer) returns integer as
begin
  return x * x;
end^
create function f_tag (x integer, pre varchar(10) = 'f') returns varchar(30) as
begin
  return pre || ':' || f_sq(x);
end^
create function f_cnt () returns integer as
begin
  return (select count(*) from t);
end^
create procedure p_use_fn (n integer) returns (a integer, b varchar(30), c integer) as
begin
  a = f_sq(n) + 1;
  b = f_tag(n);
  select sum(f_sq(id)) from t where id <= :n into :c;
end^
create procedure p_use_dyn (n varchar(30)) as
begin
  execute statement 'execute procedure ' || n;
  execute statement 'select * from p_touch';
end^
create procedure p_sel_one (n integer) returns (a integer, b integer, rc integer) as
  declare variable x integer;
  declare variable y integer;
begin
  x = -1; y = -1;
  begin
    select i, s from p_loop(:n) into :x, :y;
    rc = row_count;
  when any do
    rc = -2;
  end
  a = x; b = y;
  suspend;
end^
create procedure p_rows (lim integer) returns (id integer, v integer) as
begin
  id = 0;
  while (id < lim) do
  begin
    id = id + 1;
    v = id * 10;
    suspend;
  end
end^

create procedure p_rows_ins (k integer) returns (id integer) as
begin
  insert into t (id, name) values (900 + :k, 'probe');
  id = k;
  suspend;
end^

create procedure p_probe_q (n integer) returns (s integer, c integer) as
  declare variable x integer;
  declare variable y integer;
begin
  select sum(r.v) from p_rows(:n) r where r.id > 1 into :x;
  select count(*) from p_rows_ins(:n) q where q.id > 0 into :y;
  s = x; c = y;
  suspend;
end^

create procedure p_probe_two (n integer) returns (s integer) as
begin
  select sum(a.v + b.v) from p_rows(:n) a join p_rows(:n + 1) b on b.id = a.id into :s;
  suspend;
end^

create procedure p_probe_corr returns (s integer) as
begin
  select sum(r.v) from t join p_rows(t.id) r on 1 = 1 into :s;
  suspend;
end^
create procedure p_probe_fn (n integer) returns (r integer, tg varchar(30)) as
begin
  select f_sq(:n), f_tag(t.id, :n || 'x') from t where t.id = 1 into :r, :tg;
  suspend;
end^
create procedure p_probe_expr (n integer) returns (r integer) as
  declare variable x integer;
  declare c cursor for (select v from p_rows(:n) where id > 1);
begin
  x = (select sum(f_sq(v)) from p_rows(:n));
  x = x + f_sq(:n);
  if (exists(select 1 from p_rows(:n) where id = 2)) then
    x = x + 1;
  while ((select count(*) from p_rows(:n)) < 0) do
    x = 0;
  open c;
  fetch c into :r;
  close c;
  r = coalesce(x, 0) + coalesce(r, 0);
  suspend;
end^
set term ; ^
commit;
