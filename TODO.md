# TODO

- add banks

- [ ] Credit card transactions handling
- [X] Check user video on model download problem
- [X] Check calculations
- [X] show date
- [ ] data export
- [X] all chip view is broken
- [X] Jio Payments Bank
- [X] sbi/bobs nerd discord
- [X] View Transactions

- [ ] add chart for existing bank supports and templates

## Logo
- [X] Meesho
- [X] jio smartpoint

## Delete Transactions Feature
- [X] Add deleted_transaction_hashes table to database
- [ ] Edit transactions

## Smart SMS Scanning
- [ ] Add last_scan_timestamp to UserPreferences
- [ ] Update SmsReaderWorker - first scan: 3 months, then: last 2 days
- [ ] Save timestamp after each successful scan
- [ ] Test with week-old unscanned messages


## Future Work
- [ ] Fix transaction hash collision issue (add more unique data)
- [ ] Bulk delete feature
- [ ] Full rescan option in settings
- [ ] Cleanup deleted hashes older than 6 months

## Bank Statement Import
- [X] Bank-first flow: select bank, then accounts under that bank
- [X] If the bank has no account, offer Add Account or Add account from statement
- [X] Create the account from the statement, set it as primary, seed its balance
- [ ] Add statement parsers and sample statements for other banks (Canara Bank first)
- [ ] Validate the parsed statement bank against the bank selected in the flow
- [ ] Show account holder, IFSC and full account number from the statement on review


## AI

- [ ] BYOK
