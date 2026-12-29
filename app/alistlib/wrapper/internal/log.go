package internal

import log "github.com/sirupsen/logrus"

// MyFormatter forwards every log entry to the host application instead of
// writing it to stdout, so DroidFS can show AList logs in its own log viewer.
type MyFormatter struct {
	log.Formatter
	OnLog func(level int16, msg string)
}

func (f *MyFormatter) Format(entry *log.Entry) ([]byte, error) {
	if f.OnLog != nil {
		f.OnLog(int16(entry.Level), entry.Message)
	}
	return nil, nil
}
