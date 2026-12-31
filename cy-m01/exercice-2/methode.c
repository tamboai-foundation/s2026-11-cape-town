#include <assert.h>
#include <stdio.h>
#include <string.h>

/* Decalage de chaque lettre = lettre de la cle + rang de la lettre.
   sens = 1 pour proteger, -1 pour deproteger.
   La cle contient seulement des majuscules (au moins une). */
void transformer(char *texte, const char *cle, int sens) {
    int n = strlen(cle);
    int rang = 0; /* compte seulement les lettres */
    for (int i = 0; texte[i] != '\0'; i++) {
        char base;
        if (texte[i] >= 'A' && texte[i] <= 'Z') base = 'A';
        else if (texte[i] >= 'a' && texte[i] <= 'z') base = 'a';
        else continue;
        int pas = (cle[rang % n] - 'A' + rang) % 26;
        texte[i] = base + (texte[i] - base + sens * pas + 26) % 26;
        rang++;
    }
}

int main(void) {
    char mot[] = "CHAT";
    transformer(mot, "CLE", 1);
    assert(strcmp(mot, "ETGY") == 0);
    transformer(mot, "CLE", -1);
    assert(strcmp(mot, "CHAT") == 0);

    char message[] = "Bonjour Team Cape Town, zebre 2027 !";
    transformer(message, "DAKAR", 1);
    transformer(message, "DAKAR", -1);
    assert(strcmp(message, "Bonjour Team Cape Town, zebre 2027 !") == 0);

    /* Regle d'or : a une meme place, 26 lettres donnent 26 resultats */
    int vu[26] = {0};
    for (char c = 'A'; c <= 'Z'; c++) {
        char t[] = {c, '\0'};
        transformer(t, "K", 1);
        assert(!vu[t[0] - 'A']);
        vu[t[0] - 'A'] = 1;
    }

    printf("Tous les tests passent\n");
    return 0;
}
