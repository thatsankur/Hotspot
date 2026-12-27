package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"time"
)

type identity struct {
	Cert string `json:"cert"`
	Key  string `json:"key"`
}

func createAuthority(output io.Writer) error {
	ca := newTemplate("Hotspot Relay CA", 5)
	ca.IsCA = true
	ca.BasicConstraintsValid = true
	ca.KeyUsage = x509.KeyUsageCertSign | x509.KeyUsageCRLSign
	authority, err := issue(ca, ca, nil)
	if err != nil {
		return err
	}
	issuer, key, err := readIdentity(authority)
	if err != nil {
		return err
	}
	server := newTemplate("Hotspot Relay", 4)
	server.ExtKeyUsage = []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}
	serverID, err := issue(server, issuer, key)
	if err != nil {
		return err
	}
	return json.NewEncoder(output).Encode(map[string]identity{"authority": authority, "server": serverID})
}

func createClient(input config, output io.Writer) error {
	issuer, key, err := readIdentity(identity{Cert: input.CA, Key: input.Key})
	if err != nil {
		return err
	}
	template := newTemplate(input.Client, 2)
	template.ExtKeyUsage = []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth}
	client, err := issue(template, issuer, key)
	if err != nil {
		return err
	}
	return json.NewEncoder(output).Encode(client)
}

func newTemplate(name string, years int) *x509.Certificate {
	now := time.Now()
	return &x509.Certificate{
		Subject:   pkix.Name{CommonName: name},
		NotBefore: now.Add(-time.Hour),
		NotAfter:  now.AddDate(years, 0, 0),
		KeyUsage:  x509.KeyUsageDigitalSignature,
	}
}

func issue(template, issuer *x509.Certificate, signer *ecdsa.PrivateKey) (identity, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return identity{}, err
	}
	if signer == nil {
		signer = key
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return identity{}, err
	}
	template.SerialNumber = serial.Add(serial, big.NewInt(1))
	cert, err := x509.CreateCertificate(rand.Reader, template, issuer, &key.PublicKey, signer)
	if err != nil {
		return identity{}, err
	}
	privateDER, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return identity{}, err
	}
	return identity{
		Cert: string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert})),
		Key:  string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: privateDER})),
	}, nil
}

func readIdentity(value identity) (*x509.Certificate, *ecdsa.PrivateKey, error) {
	certBlock, _ := pem.Decode([]byte(value.Cert))
	keyBlock, _ := pem.Decode([]byte(value.Key))
	if certBlock == nil || keyBlock == nil {
		return nil, nil, errors.New("Invalid OpenVPN authority")
	}
	certificate, err := x509.ParseCertificate(certBlock.Bytes)
	if err != nil {
		return nil, nil, err
	}
	privateKey, err := x509.ParsePKCS8PrivateKey(keyBlock.Bytes)
	if err != nil {
		return nil, nil, err
	}
	ecdsaKey, ok := privateKey.(*ecdsa.PrivateKey)
	if !ok {
		return nil, nil, errors.New("Unexpected OpenVPN authority key type")
	}
	return certificate, ecdsaKey, nil
}
