INSERT INTO institute VALUES (1,'Институт Альфа'),(2,'Институт Бета');
INSERT INTO department VALUES (31,310,'Кафедра моделей',1),(32,NULL,'Кафедра систем',2);
INSERT INTO program VALUES (41,410,'Модели',1),(42,NULL,'Системы',2);
INSERT INTO entity VALUES
    ('GROUP',11,'ТЕСТ-11','тест-11'),('GROUP',12,'ТЕСТ-12','тест-12'),
    ('TEACHER',11,'Лектор Альфа','лектор альфа'),('TEACHER',12,'Лектор Бета','лектор бета'),
    ('ROOM',11,'А-11','а-11');
INSERT INTO study_group(id,institute_id,program_id,course,study_form) VALUES (11,1,41,2,'Очная'),(12,2,42,1,'Заочная');
INSERT INTO teacher(id,department_id) VALUES (11,31),(12,32);
INSERT INTO subgroup VALUES (51,11,101,'Левая'),(52,12,101,'Правая');

INSERT INTO academic_period VALUES ('semester:1',1,20976,21003),('weeks:201,202,203,204',2,21004,21031);
INSERT INTO academic_week VALUES
    ('semester:1',1,101),('semester:1',2,NULL),
    ('weeks:201,202,203,204',1,201),('weeks:201,202,203,204',2,202),
    ('weeks:201,202,203,204',3,203),('weeks:201,202,203,204',4,204);
INSERT INTO observed_academic_period VALUES (1,'weeks:201,202,203,204',21011,21004,21031);
INSERT INTO observed_academic_week VALUES (21004,1,'ODD'),(21011,2,'EVEN'),(21012,NULL,NULL);
INSERT INTO schedule VALUES
    (1,'GROUP',11,'semester:1','101','ODD',20976,1,101,100,'2027-06-07T10:00:00.000'),
    (2,'GROUP',11,'weeks:201,202,203,204','201','ODD',21004,1,201,200,'2027-07-05T10:00:00.000'),
    (3,'GROUP',11,'weeks:201,202,203,204','202','EVEN',21011,2,202,300,'2027-07-12T10:00:00.000'),
    (4,'TEACHER',11,'weeks:201,202,203,204','','ODD',21004,1,NULL,250,'2027-07-05T11:00:00.000'),
    (5,'GROUP',12,'weeks:201,202,203,204','201','ODD',21004,1,201,210,'2027-07-05T10:10:00.000'),
    (6,'TEACHER',12,'weeks:201,202,203,204','','EVEN',21011,2,NULL,310,'2027-07-12T10:10:00.000');
INSERT INTO schedule_day VALUES
    (1,1,'Пн'),(2,1,'Пн'),(2,2,'Вт'),(3,1,'Пн'),(4,1,'Пн'),(5,1,'Пн'),(6,1,'Пн');
INSERT INTO lesson VALUES
    (61,NULL,1,'08:00–09:35','ODD','Архив',NULL,NULL,NULL,NULL,11,NULL,NULL),
    (62,'fixture-shared',1,'08:00–09:35','ODD','Модели','А-11','лекция',1,2,11,11,NULL),
    (63,NULL,2,'09:45–11:20','BOTH','Практика, п/г 3','Б-12',NULL,NULL,NULL,11,12,NULL),
    (64,NULL,2,'09:45–11:20','BOTH','Семинар','А-11',NULL,NULL,NULL,11,11,51),
    (65,NULL,1,'08:00–09:35','EVEN','Системы','Б-12','лаб',2,2,11,12,NULL),
    (66,NULL,1,'08:00–09:35','BOTH','Проект',NULL,NULL,NULL,NULL,12,12,NULL);
INSERT INTO schedule_lesson VALUES
    (1,1,0,61,'архив',NULL,NULL,NULL,NULL),
    (2,1,0,62,'лекция','Лектор Альфа',NULL,'основной','{"type":"wholeGroup"}'),
    (2,1,1,63,'подгруппа','Лектор Бета',NULL,NULL,NULL),
    (2,1,2,64,'подгруппа','Лектор Альфа',NULL,NULL,NULL),
    (3,1,0,65,'лаб','Лектор Бета',NULL,NULL,'{"type":"subgroups","namesById":{"102":"Вторая"}}'),
    (4,1,0,62,'лекция',NULL,'ТЕСТ-11',NULL,NULL),
    (5,1,0,66,'проект','Лектор Бета',NULL,NULL,NULL),
    (5,1,1,66,'проект','Лектор Бета',NULL,NULL,NULL),
    (6,1,0,65,'лаб',NULL,'ТЕСТ-11',NULL,NULL);
INSERT INTO directory_refresh VALUES ('GROUPS',1000),('TEACHERS',2000);
INSERT INTO university_sync_progress VALUES ('weeks:201,202,203,204','groups','done'),('weeks:201,202,203,204','teachers',NULL);
UPDATE university_sync_state SET last_completed_at=900,run_key='run-1',period_key='weeks:201,202,203,204',started_at=1100 WHERE id=1;
INSERT INTO university_schedule_failure VALUES ('GROUP',11,'weeks:201,202,203,204','203');
